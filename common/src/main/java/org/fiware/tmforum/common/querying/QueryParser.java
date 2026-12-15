package org.fiware.tmforum.common.querying;

import io.github.wistefan.mapping.JavaObjectMapper;
import io.github.wistefan.mapping.NgsiLdAttribute;
import io.github.wistefan.mapping.QueryAttributeType;
import io.github.wistefan.mapping.ReservedWordHandler;
import io.github.wistefan.mapping.annotations.AttributeGetter;
import io.github.wistefan.mapping.annotations.AttributeType;
import io.github.wistefan.mapping.annotations.RelationshipObject;
import io.micronaut.context.annotation.Bean;
import lombok.RequiredArgsConstructor;

import lombok.extern.slf4j.Slf4j;
import org.fiware.tmforum.common.configuration.GeneralProperties;
import org.fiware.tmforum.common.domain.Entity;
import org.fiware.tmforum.common.exception.QueryException;

import javax.smartcardio.ATR;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.*;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.github.wistefan.mapping.JavaObjectMapper.getGetterMethodByName;

import static org.fiware.tmforum.common.querying.Operator.GREATER_THAN;
import static org.fiware.tmforum.common.querying.Operator.GREATER_THAN_EQUALS;
import static org.fiware.tmforum.common.querying.Operator.LESS_THAN;
import static org.fiware.tmforum.common.querying.Operator.LESS_THAN_EQUALS;
import static org.fiware.tmforum.common.querying.Operator.REGEX;

@Slf4j
@Bean
@RequiredArgsConstructor
public class QueryParser {

    /**
     * JSON-LD reserved keywords carried in TMF payloads are persisted on
     * {@link org.fiware.tmforum.common.domain.Entity} under sanitised
     * NGSI-LD attribute names because NGSI-LD reserves the {@code @}-prefixed
     * forms structurally. To let clients filter by the natural TMF JSON name
     * (e.g. {@code ?@type=BlueprintProductSpecification}), we rewrite the
     * query path segments to the persisted internal names before resolving
     * the attribute against the target class.
     *
     * The {@code @id} entry maps to the unprefixed {@code id}, which is then
     * picked up by the single-segment {@code id} shortcut further down and
     * routed to NGSI-LD's native {@code id=} URL parameter — same end result
     * as a direct {@code ?id=...} query.
     */
    private static final Map<String, String> JSON_LD_RESERVED_TO_ENTITY_FIELD = Map.of(
            "@id", "id",
            "@type", "atType",
            "@baseType", "atBaseType",
            "@schemaLocation", "atSchemaLocation");

    private static List<String> translateJsonLdReservedTokens(List<String> pathParts) {
        // A top-level href always equals the entity id, so it is routed through the same id shortcut
        // (supports comma-separated values). Nested paths such as relatedParty.href are left untouched.
        if (pathParts.size() == 1 && "href".equals(pathParts.get(0))) {
            return List.of("id");
        }
        return pathParts.stream()
                .map(p -> JSON_LD_RESERVED_TO_ENTITY_FIELD.getOrDefault(p, p))
                .toList();
    }

    protected final GeneralProperties generalProperties;

    // Keys for the "well-known" fields
    public static final String OFFSET_KEY = "offset";
    public static final String LIMIT_KEY = "limit";
    public static final String FIELDS_KEY = "fields";
    public static final String SORT_KEY = "sort";

    public static final String NGSI_LD_AND = ";";

    // the "," in tm-forum values is an or
    public static final String TMFORUM_OR_VALUE = ",";

    // the ";" in tm-forum parameters is an or
    public static final String TMFORUM_OR_KEY = ";";
    public static final String TMFORUM_AND = "&";

    // TMForum marks a sort field as descending by prefixing it with "-", e.g. sort=name,-billDate
    private static final String SORT_DESCENDING_PREFIX = "-";

    /**
     * Boolean literals of the NGSI-LD query language. The brokers only accept them lower-case,
     * e.g. "True" is not a boolean but an unquoted string and breaks the query.
     */
    private static final Pattern BOOLEAN_LITERAL_PATTERN = Pattern.compile("true|false");

    /**
     * The operators comparing by order, as opposed to the ones comparing by equality. They require
     * the compared values to have an order, which booleans do not.
     */
    private static final Set<String> ORDERING_OPERATORS = Set.of(
            GREATER_THAN.getNgsiLdOperator(),
            GREATER_THAN_EQUALS.getNgsiLdOperator(),
            LESS_THAN.getNgsiLdOperator(),
            LESS_THAN_EQUALS.getNgsiLdOperator());

    /**
     * Number literals of the NGSI-LD query language, which follow the JSON number syntax. Java's
     * {@link Double#parseDouble} is deliberately not used for the check: it also accepts "NaN",
     * "Infinity", "1d" and hex floats like "0x1p1", none of which are valid in a query.
     */
    private static final Pattern NUMBER_LITERAL_PATTERN =
            Pattern.compile("-?(0|[1-9]\\d*)(\\.\\d+)?([eE][-+]?\\d+)?");

    // NGSI-LD's native "not equal" operator, used to rewrite the `.regex` "not equal" idiom below
    private static final String NGSI_LD_NOT_EQUALS = "!=";

    /**
     * Idiom used to express "not equal to X" via a negative-lookahead regex: {@code ^(?!X$).*$}. When
     * {@link GeneralProperties#isOptimizeRegexNotEquals()} is enabled, a {@code .regex} filter matching
     * this idiom is rewritten to NGSI-LD's native {@code !=} instead of forwarding a broker-side pattern
     * match, since not every broker's regex engine supports lookahead (e.g. Scorpio's PostgreSQL-backed
     * POSIX regex doesn't).
     */
    private static final Pattern NOT_EQUALS_REGEX_IDIOM = Pattern.compile("^\\^\\(\\?!(.+?)\\$\\)\\.\\*\\$$");

    // NGSI-LD's orderBy suffixes a field with ";desc" to sort descending; omitting it means ascending
    private static final String ORDER_BY_DESCENDING_SUFFIX = ";desc";

    /**
     * Translates the TMForum {@code sort} query parameter (comma-separated list of properties,
     * optionally prefixed with "-" for descending, e.g. {@code sort=name,-billDate}) into the
     * NGSI-LD {@code orderBy} syntax (comma-separated list of "property;direction" pairs, direction
     * defaulting to ascending when omitted, e.g. {@code orderBy=name,billDate;desc}).
     *
     * @param queryClass class used to resolve the sorted attributes to their NGSI-LD path
     * @param parameters the request's query parameters
     * @return the NGSI-LD {@code orderBy} value, or {@code null} if no {@code sort} was requested
     */
    public String toOrderBy(Class<?> queryClass, Map<String, List<String>> parameters) {
        List<String> sortValues = parameters.get(SORT_KEY);
        if (sortValues == null || sortValues.isEmpty()) {
            return null;
        }
        String orderBy = sortValues.stream()
                .flatMap(value -> Arrays.stream(value.split(TMFORUM_OR_VALUE)))
                .filter(sortField -> !sortField.isBlank())
                .map(sortField -> toOrderByPart(queryClass, sortField))
                .collect(Collectors.joining(TMFORUM_OR_VALUE));
        return orderBy.isBlank() ? null : orderBy;
    }

    private String toOrderByPart(Class<?> queryClass, String sortField) {
        boolean descending = sortField.startsWith(SORT_DESCENDING_PREFIX);
        String attributeName = descending ? sortField.substring(1) : sortField;

        List<String> path = translateJsonLdReservedTokens(Arrays.asList(attributeName.split("\\.")));
        NgsiLdAttribute attribute = JavaObjectMapper.getNGSIAttributePath(path, queryClass);
        List<String> resolvedPath = new ArrayList<>(attribute.path().isEmpty()
                ? path.stream().map(ReservedWordHandler::escapeReservedWords).toList()
                : attribute.path());

        String first = resolvedPath.remove(0);
        String attrPath = first + String.join("", resolvedPath.stream().map(this::mapPathPart).toList());

        return descending ? attrPath + ORDER_BY_DESCENDING_SUFFIX : attrPath;
    }

    public static boolean hasFilter(Map<String, List<String>> values) {
        //remove the "non-filtering" keys
        values.remove(OFFSET_KEY);
        values.remove(LIMIT_KEY);
        values.remove(FIELDS_KEY);
        values.remove(SORT_KEY);
        // if something is left, we have filter
        return !values.isEmpty();
    }

    private static String removeWellKnownParameters(String queryString) {
        // Using linked list as the list returned by asList method is fixed-size
        // so the remove method raises a non implemented exception
        List<String> parameters = new LinkedList<>(Arrays.asList(queryString.split(TMFORUM_AND)));
        List<String> wellKnownParams = parameters
                .stream()
                .filter(p -> p.startsWith(LIMIT_KEY)
                        || p.startsWith(FIELDS_KEY)
                        || p.startsWith(OFFSET_KEY)
                        || p.startsWith(SORT_KEY)
                )
                .toList();
        // not part of the query
        parameters.removeAll(wellKnownParams);
        return String.join(TMFORUM_AND, parameters);
    }

    /**
     * Private-use characters standing in for a {@code & ; =} that arrived percent-encoded in a request's
     * query string. Those are the TMForum filter syntax's delimiters: once decoded, a literal one in a
     * value (e.g. {@code name=a%26b}) is indistinguishable from the delimiter and splits the filter.
     */
    private static final char ENCODED_AND = '\uE000';
    private static final char ENCODED_OR_KEY = '\uE001';
    private static final char ENCODED_EQUALS = '\uE002';
    private static final char ENCODED_LESS_THAN = '\uE003';
    private static final char ENCODED_GREATER_THAN = '\uE004';

    /**
     * Translates the <b>raw</b> (still percent-encoded) query string of a request. A {@code &}, {@code ;}
     * or {@code =} that was percent-encoded is a literal character of a value, not TMForum syntax, so it
     * is protected through the translation and restored in the resulting NGSI-LD query. Everything else is
     * handled exactly as in {@link #toNgsiLdQuery(Class, String)} - notably, an encoded {@code ,} stays an
     * OR separator, since common HTTP clients encode the commas of an OR list.
     *
     * @param queryClass     class used to resolve the queried attributes
     * @param rawQueryString the request's query string, as sent (not decoded)
     * @return the NGSI-LD query parameters
     * @throws QueryException if the query string is not validly percent-encoded
     */
    public QueryParams toNgsiLdQueryFromRaw(Class<?> queryClass, String rawQueryString) {
        String protectedQuery = protectEncodedComparisons(rawQueryString)
                .replaceAll("(?i)%26", String.valueOf(ENCODED_AND))
                .replaceAll("(?i)%3B", String.valueOf(ENCODED_OR_KEY))
                .replaceAll("(?i)%3D", String.valueOf(ENCODED_EQUALS));
        String decoded;
        try {
            // a "+" is a plain "+" in a URI query (only form-encoding turns it into a space)
            decoded = URLDecoder.decode(protectedQuery.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new QueryException("The query string is not validly percent-encoded.");
        }
        validateFilterValues(decoded);
        QueryParams params = toNgsiLdQuery(queryClass, decoded);
        Map<String, String> booleanFilters = params.booleanFilters() == null ? null
                : params.booleanFilters().entrySet().stream()
                .collect(Collectors.toMap(e -> restoreEncoded(e.getKey()), e -> restoreEncoded(e.getValue())));
        return new QueryParams(restoreEncoded(params.id()), restoreEncoded(params.type()),
                restoreEncoded(params.query()), booleanFilters);
    }

    /**
     * Resolves, per parameter, which percent-encoded characters belong to the filter <em>syntax</em> and which
     * to the <em>value</em>. Everything before the parameter's first literal {@code =} is the attribute and
     * its operator; everything after is the value:
     * <ul>
     *     <li>In the operator part, the fully encoded forms TMF630 Part 1 (4.4) lists are kept as operators:
     *     {@code %3E%3D} is {@code >=} and {@code %3C%3D} is {@code <=}. A parameter without any literal
     *     {@code =} but with an encoded one ({@code status%3Dactive}) keeps that first {@code %3D} as its
     *     {@code =}, as the plain decoding always did.</li>
     *     <li>In the value part, an encoded {@code <} or {@code >} is a character of the value, not a
     *     comparison (e.g. {@code name=a%3Cb}).</li>
     * </ul>
     */
    private static String protectEncodedComparisons(String rawQueryString) {
        // the raw & and ; are the parameter separators; the encoded ones are literal and not matched
        StringBuilder result = new StringBuilder();
        for (String chunk : rawQueryString.split("(?<=[&;])")) {
            int equalsIndex = chunk.indexOf('=');
            String operatorPart = equalsIndex < 0 ? chunk : chunk.substring(0, equalsIndex + 1);
            String valuePart = equalsIndex < 0 ? "" : chunk.substring(equalsIndex + 1);

            operatorPart = operatorPart
                    .replaceAll("(?i)%3C%3D", "<=")
                    .replaceAll("(?i)%3E%3D", ">=");
            if (equalsIndex < 0) {
                // no literal "=": the first encoded one has to be the one separating attribute and value
                operatorPart = operatorPart.replaceFirst("(?i)%3D", "=");
            }
            valuePart = valuePart
                    .replaceAll("(?i)%3C", String.valueOf(ENCODED_LESS_THAN))
                    .replaceAll("(?i)%3E", String.valueOf(ENCODED_GREATER_THAN));
            result.append(operatorPart).append(valuePart);
        }
        return result.toString();
    }

    private static String restoreEncoded(String value) {
        return value == null ? null : value
                .replace(ENCODED_LESS_THAN, '<')
                .replace(ENCODED_GREATER_THAN, '>')
                .replace(ENCODED_AND, '&')
                .replace(ENCODED_OR_KEY, ';')
                .replace(ENCODED_EQUALS, '=');
    }

    public QueryParams toNgsiLdQuery(Class<?> queryClass, String queryString) {
        queryString = removeWellKnownParameters(queryString);

        List<String> parameters;
        LogicalOperator logicalOperator = LogicalOperator.AND;
        // tm-forum does not define queries combining AND and OR
        if (queryString.contains(TMFORUM_AND) && queryString.contains(TMFORUM_OR_KEY)) {
            throw new QueryException("Combining AND(&) and OR(;) on query level is not supported by the TMForum API.");
        }
        if (queryString.contains(TMFORUM_AND)) {
            parameters = Arrays.asList(queryString.split(TMFORUM_AND));
            logicalOperator = LogicalOperator.AND;
        } else if (queryString.contains(TMFORUM_OR_KEY)) {
            parameters = Arrays.asList(queryString.split(TMFORUM_OR_KEY));
            logicalOperator = LogicalOperator.OR;
        } else {
            //query is just a single parameter query
            parameters = List.of(queryString);
        }

        Stream<QueryPart> queryPartsStream = parameters
                .stream()
                .map(this::parseParameter);

        // collect the or values to single entries if they use the same key
        if (logicalOperator == LogicalOperator.OR) {
            Map<String, List<QueryPart>> collectedParts = queryPartsStream.collect(
                    Collectors.toMap(QueryPart::attribute, qp -> new ArrayList<>(List.of(qp)),
                            (qp1, qp2) -> {
                                qp1.addAll(qp2);
                                return qp1;
                            }));
            queryPartsStream = collectedParts.entrySet().stream()
                    .flatMap(entry -> combineParts(entry.getKey(), entry.getValue()).stream());
        }
        List<String> ids = new ArrayList<>();
        List<String> types = new ArrayList<>();

        // Phase 1: resolve all query parts, tracking known-boolean and unknown conditions
        List<ResolvedCondition> resolvedConditions = new ArrayList<>();
        queryPartsStream.forEach(qp -> {
            List<String> path = translateJsonLdReservedTokens(
                    Arrays.asList(qp.attribute().split("\\.")));
            NgsiLdAttribute attribute = JavaObjectMapper.getNGSIAttributePath(
                    path,
                    queryClass);
            boolean isKnown = !attribute.path().isEmpty();
            if (!isKnown) {
                log.info("Attribute {} does not have a path in the base class. Get path to additional attributes.", qp.attribute());
                attribute = getPathToAdditionalAttributes(qp);
            }
            if (attribute.path().size() == 1 && attribute.path().contains("id")) {
                ids.add(qp.value());
                return;
            }
            if (attribute.path().size() == 1 && attribute.path().contains("type")) {
                types.add(qp.value());
                return;
            }
            resolvedConditions.add(new ResolvedCondition(qp, attribute, isKnown));
        });

        // Phase 2: extract known-boolean conditions for post-filtering
        // (workaround for Scorpio PostgreSQL ARRAY type mismatch bug when mixing boolean + unknown)
        boolean hasKnownBoolean = resolvedConditions.stream()
                .anyMatch(rc -> rc.isKnown && rc.attribute.type() == QueryAttributeType.BOOLEAN);
        boolean hasUnknown = resolvedConditions.stream()
                .anyMatch(rc -> !rc.isKnown);

        Map<String, String> booleanFilters = new LinkedHashMap<>();
        List<ResolvedCondition> remainingConditions = new ArrayList<>(resolvedConditions);
        if (hasKnownBoolean && hasUnknown && logicalOperator == LogicalOperator.AND) {
            remainingConditions.removeIf(rc -> {
                if (rc.isKnown && rc.attribute.type() == QueryAttributeType.BOOLEAN) {
                    booleanFilters.put(rc.queryPart.attribute(), rc.queryPart.value());
                    return true;
                }
                return false;
            });
        }

        // Phase 3: build NGSI-LD query string
        // For AND queries with OR-value conditions (comma-separated values in a single param),
        // Scorpio v5 does not support the valueList format attr==(v1,v2).
        // Instead, distribute using top-level NGSI-LD OR (|):
        //   base;attr=="v1"|base;attr=="v2"
        // Since NGSI-LD ; binds tighter than |, this correctly means (base AND v1) OR (base AND v2).
        // Only done when generalProperties.getSplitOrValues() is true (Scorpio 5) - the split itself
        // triggers a separate Scorpio bug where type= isn't applied to every | branch, so brokers that
        // support the native valueList format directly (Scorpio 6+) should disable it.
        String query;
        if (logicalOperator == LogicalOperator.AND) {
            // a regex pattern may legitimately contain a "," - it must not be split into OR'd values
            List<ResolvedCondition> orValueConditions = generalProperties.getSplitOrValues()
                    ? remainingConditions.stream()
                            .filter(rc -> !rc.queryPart.operator().equals(REGEX.getNgsiLdOperator())
                                    && rc.queryPart.value().contains(TMFORUM_OR_VALUE))
                            .toList()
                    : List.of();

            if (!orValueConditions.isEmpty()) {
                List<ResolvedCondition> regularConditions = remainingConditions.stream()
                        .filter(rc -> !orValueConditions.contains(rc))
                        .toList();

                String baseQuery = regularConditions.stream()
                        .map(rc -> toQueryString(
                                applyRegexNotEqualsOptimization(
                                        getQueryPart(copyAttribute(rc.attribute), rc.queryPart, isRelationship(queryClass, rc.attribute))),
                                rc.attribute.type()))
                        .collect(Collectors.joining(NGSI_LD_AND));

                // For each OR-value condition, produce one predicate string per individual value
                List<List<String>> orGroups = orValueConditions.stream()
                        .map(rc -> Arrays.stream(rc.queryPart.value().split(TMFORUM_OR_VALUE))
                                .map(v -> toQueryString(
                                        applyRegexNotEqualsOptimization(getQueryPart(copyAttribute(rc.attribute),
                                                new QueryPart(rc.queryPart.attribute(), rc.queryPart.operator(), v),
                                                isRelationship(queryClass, rc.attribute))),
                                        rc.attribute.type()))
                                .collect(Collectors.toList()))
                        .collect(Collectors.toList());

                // Cartesian product of OR groups, prepend base to each combination
                query = cartesianProduct(orGroups).stream()
                        .map(combo -> {
                            List<String> parts = new ArrayList<>();
                            if (!baseQuery.isEmpty()) parts.add(baseQuery);
                            parts.addAll(combo);
                            return String.join(NGSI_LD_AND, parts);
                        })
                        .collect(Collectors.joining("|"));
            } else {
                query = remainingConditions.stream()
                        .map(rc -> toQueryString(
                                applyRegexNotEqualsOptimization(
                                        getQueryPart(rc.attribute, rc.queryPart, isRelationship(queryClass, rc.attribute))),
                                rc.attribute.type()))
                        .collect(Collectors.joining(NGSI_LD_AND));
            }
        } else {
            String ngsidOrKey = generalProperties.getNgsildOrQueryKey();
            query = remainingConditions.stream()
                    .map(rc -> toQueryString(
                            applyRegexNotEqualsOptimization(
                                    getQueryPart(rc.attribute, rc.queryPart, isRelationship(queryClass, rc.attribute))),
                            rc.attribute.type()))
                    .collect(Collectors.joining(ngsidOrKey));
        }

        String idList = null;
        if (!ids.isEmpty()) {
            idList = String.join(",", ids);
        }
        String typeList = null;
        if (!types.isEmpty()) {
            typeList = String.join(",", types);
        }
        if (query.isEmpty()) {
            query = null;
        }
        return new QueryParams(idList, typeList, query, booleanFilters);
    }

    private NgsiLdAttribute getPathToAdditionalAttributes(QueryPart queryPart) {
        List<String> path = new ArrayList<>(
                Arrays.stream(queryPart.attribute().split("\\."))
                        .map(ReservedWordHandler::escapeReservedWords)
                        .toList());

        if (isBoolean(queryPart.value())) {
            return new NgsiLdAttribute(path, QueryAttributeType.BOOLEAN);
        }
        if (isNumber(queryPart.value())) {
            return new NgsiLdAttribute(path, QueryAttributeType.NUMBER);
        }
        return new NgsiLdAttribute(path, QueryAttributeType.STRING);

    }

    private static boolean isNumber(String theValue) {
        try {
            Double.parseDouble(theValue);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isBoolean(String theValue) {
        if (theValue.equals("true") || theValue.equals("false")) {
            return true;
        }
        return false;
    }

    private static boolean isRelationship(Class<?> queryClass, NgsiLdAttribute attribute) {
        log.debug("Is relationship? {}", attribute);

        Optional<Annotation> relevantAnnotation = getGetterMethodByName(queryClass, attribute.path().get(0))
                .flatMap(m -> Arrays.stream(m.getAnnotations()))
                .filter(AttributeGetter.class::isInstance)
                .filter(annotation -> (annotation instanceof AttributeGetter attributeGetter || annotation instanceof RelationshipObject))
                .findFirst();
        if (relevantAnnotation.isEmpty()) {
            return false;
        }
        return relevantAnnotation.map(annotation -> {
            if (annotation instanceof AttributeGetter attributeGetter) {
                return attributeGetter.value().equals(AttributeType.RELATIONSHIP)
                        || attributeGetter.value().equals(AttributeType.RELATIONSHIP_LIST);
            }
            if (annotation instanceof RelationshipObject) {
                return true;
            }
            return false;
        }).get();
    }

    private QueryPart getQueryPart(NgsiLdAttribute attribute, QueryPart qp, boolean isRel) {
        // The query part will depend on the type of query
        // if the query is to a relationship subproperties will be joined with .
        // if the query is to a property with structured values the path will be
        // added between brackets

        String attrPath;
        if (isRel) {
            attrPath = String.join(".", attribute.path());
            // remove .id, since it will be added in case of referenced entities
            if (attrPath.endsWith(".id")) {
                attrPath = attrPath.substring(0, attrPath.length() - 3);
            }
        } else {
            String first = attribute.path().remove(0);
            attrPath = first + String.join("", attribute.path()
                    .stream()
                    .map(this::mapPathPart)
                    .toList());
        }

        return new QueryPart(
                attrPath,
                qp.operator(),
                qp.value());
    }

    /**
     * When {@code queryPart} came from a {@code .regex} filter whose value matches the "not equal"
     * idiom {@code ^(?!X$).*$}, rewrites it to NGSI-LD's native {@code !=} comparison instead of the
     * pattern-match operator {@code ~=}. Controlled by {@link GeneralProperties#isOptimizeRegexNotEquals()}.
     *
     * @param queryPart the query part to (maybe) rewrite
     * @return the rewritten query part, or the original one unchanged if it doesn't apply
     */
    private QueryPart applyRegexNotEqualsOptimization(QueryPart queryPart) {
        if (!queryPart.operator().equals(REGEX.getNgsiLdOperator()) || !generalProperties.isOptimizeRegexNotEquals()) {
            return queryPart;
        }
        Matcher matcher = NOT_EQUALS_REGEX_IDIOM.matcher(queryPart.value());
        if (!matcher.matches()) {
            return queryPart;
        }
        return new QueryPart(queryPart.attribute(), NGSI_LD_NOT_EQUALS, matcher.group(1));
    }

    private String mapPathPart(String part) {
        if (generalProperties.getUseDotSeperator()) {
            return "." + part;
        } else {
            return "[" + part + "]";
        }
    }

    /**
     * Rejects the ordering operators ({@code .gt}, {@code .gte}, {@code .lt}, {@code .lte}) for
     * boolean attributes, since there is no order to compare two booleans by. Brokers do not handle
     * such a query gracefully - Orion-LD 1.9.0 terminates on it - so it must not be forwarded.
     *
     * @param queryPart          the query part to check
     * @param queryAttributeType type of the queried attribute on the queried class
     * @throws QueryException if the operator cannot be applied to the attribute's type
     */
    private static void validateOperator(QueryPart queryPart, QueryAttributeType queryAttributeType) {
        if (queryAttributeType == QueryAttributeType.BOOLEAN
                && ORDERING_OPERATORS.contains(queryPart.operator())) {
            throw new QueryException(String.format("%s cannot be compared with %s, it is a boolean attribute.",
                    queryPart.attribute(), queryPart.operator()));
        }
        if (queryPart.operator().equals(REGEX.getNgsiLdOperator()) && queryAttributeType != QueryAttributeType.STRING) {
            throw new QueryException(String.format("%s cannot be compared with %s, regex only applies to string attributes.",
                    queryPart.attribute(), queryPart.operator()));
        }
    }

    /**
     * Encodes a single filter value for the NGSI-LD query language, according to the type the
     * attribute has on the queried class. Only string values are quoted - boolean and number values
     * are literals in the query language and therefore have to be passed through unquoted, which
     * makes them part of the query's grammar: a value that is not a valid literal produces a query
     * the broker rejects. Such values are rejected here instead, so the caller gets a 400 explaining
     * the invalid parameter, rather than a 500 from the failed broker call.
     *
     * @param attribute name of the queried attribute, only used for the error message
     * @param value     the value to encode
     * @param type      type of the attribute on the queried class
     * @return the encoded value, ready to be concatenated into the NGSI-LD query
     */
    private String encodeValue(String attribute, String value, QueryAttributeType type) {
        return switch (type) {
            case STRING -> encodeStringValue(value);
            case BOOLEAN -> validateLiteral(attribute, value, BOOLEAN_LITERAL_PATTERN, "boolean");
            case NUMBER -> validateLiteral(attribute, value, NUMBER_LITERAL_PATTERN, "number");
        };
    }

    /**
     * @param attribute name of the queried attribute, only used for the error message
     * @param value     the value to check
     * @param pattern   literal syntax the value has to comply with
     * @param typeName  name of the expected type, only used for the error message
     * @return the value, trimmed of the surrounding whitespace the brokers ignore anyway
     * @throws QueryException if the value is not a valid literal of the expected type
     */
    private static String validateLiteral(String attribute, String value, Pattern pattern, String typeName) {
        String trimmedValue = value.trim();
        if (!pattern.matcher(trimmedValue).matches()) {
            throw new QueryException(
                    String.format("%s is not a valid %s value for attribute %s.", value, typeName, attribute));
        }
        return trimmedValue;
    }

    /**
     * Rejects the filter values that the brokers (Scorpio) cannot evaluate inside the NGSI-LD query: they answer
     * with an internal error, which would otherwise reach the client as a 500 although the problem is the
     * requested value. These are any {@code %} (the broker decodes the query a second time and fails on it, or
     * silently matches something else), any parenthesis, and an apostrophe that is the whole value. An apostrophe
     * inside a word is evaluated correctly and stays valid. Regex filters ({@code *=}) are not checked.
     * <p>
     * Only applied to queries coming from a request: the internal callers of
     * {@link #toNgsiLdQuery(Class, String)} pass query templates (e.g. {@code callback=%s}) where these
     * characters are placeholders.
     *
     * @param decodedQuery the percent-decoded query string, with the encoded delimiters still protected
     * @throws QueryException if a filter value cannot be evaluated by the broker
     */
    private static void validateFilterValues(String decodedQuery) {
        for (String param : decodedQuery.split("[&;]")) {
            int equalsIndex = param.indexOf('=');
            if (equalsIndex < 0 || param.contains("*=")) {
                continue;
            }
            String value = param.substring(equalsIndex + 1);
            boolean hasUnsupportedChar = value.indexOf('%') >= 0 || value.indexOf('(') >= 0 || value.indexOf(')') >= 0;
            boolean hasLoneApostrophe = Arrays.stream(value.split("[,|]", -1)).anyMatch(part -> part.trim().equals("'"));
            if (hasUnsupportedChar || hasLoneApostrophe) {
                throw new QueryException(String.format(
                        "%s is not a supported value, filtering by %%, parentheses or a lone apostrophe is not supported",
                        param.replaceAll("[\\uE000-\\uE004]", "")));
            }
        }
    }

    private String encodeStringValue(String value) {
        String ngsildOrValue = generalProperties.getNgsildOrQueryValue();
        if (value.contains(ngsildOrValue)) {
            // remove the beginning ( and ending )
            // String noBraces = value.substring(1, value.length() - 1);
            String format = "(%s)";

            if (!generalProperties.getEncloseQuery()) {
                format = "%s";
            }

            return String.format(format, Arrays.stream(value.split(String.format("\\%s", ngsildOrValue)))
                    .map(v -> String.format("\"%s\"", v))
                    .collect(Collectors.joining(ngsildOrValue)));

        } else if (value.contains(NGSI_LD_AND)) {
            // remove the beginning ( and ending )
            //String noBraces = value.substring(1, value.length() - 1);
            return String.format("(%s)", Arrays.stream(value.split(String.format("\\%s", NGSI_LD_AND)))
                    .map(v -> String.format("\"%s\"", v))
                    .collect(Collectors.joining(NGSI_LD_AND)));
        } else {
            return String.format("\"%s\"", value);
        }
    }

    private List<QueryPart> combineParts(String attribute, List<QueryPart> uncombinedParts) {
        Map<String, List<QueryPart>> collectedParts = uncombinedParts.stream()
                .collect(
                        Collectors.toMap(QueryPart::operator, qp -> new ArrayList<>(List.of(qp)),
                                (qp1, qp2) -> {
                                    qp1.addAll(qp2);
                                    return qp1;
                                }));
        return collectedParts
                .entrySet()
                .stream()
                .map(entry -> {
                    String value = entry.getValue()
                            .stream()
                            .map(QueryPart::value)
                            .collect(Collectors.joining(TMFORUM_OR_VALUE));

                    return new QueryPart(attribute, entry.getKey(), value);
                })
                .collect(Collectors.toList());
    }

    private String toQueryString(QueryPart queryPart, QueryAttributeType queryAttributeType) {

        validateOperator(queryPart, queryAttributeType);

        // a regex pattern may legitimately contain a "," - it must not be split into OR'd values
        boolean isRegex = queryPart.operator().equals(REGEX.getNgsiLdOperator());
        if (!isRegex && queryPart.value().contains(TMFORUM_OR_VALUE)) {
            String theQuery = "";
            List<String> encodedValues = new ArrayList<>(Arrays.stream(queryPart.value().split(TMFORUM_OR_VALUE))
                    .map(v -> encodeValue(queryPart.attribute(), v, queryAttributeType))
                    .toList());

            if (generalProperties.getIncludeAttributeInList()) {
                theQuery = encodedValues
                        .stream()
                        .map(v -> String.format("%s%s%s", queryPart.attribute(), queryPart.operator(), v))
                        .collect(Collectors.joining(generalProperties.getNgsildOrQueryValue()));
                if (generalProperties.getEncloseQuery()) {
                    return "(" + theQuery + ")";
                }
            } else {
                if (generalProperties.getEncloseQuery()) {
                    return String.format("%s%s(%s)", queryPart.attribute(), queryPart.operator(), encodedValues
                            .stream()
                            .collect(Collectors.joining(generalProperties.getNgsildOrQueryValue())));
                } else {
                    return String.format("%s%s%s", queryPart.attribute(), queryPart.operator(), encodedValues
                            .stream()
                            .collect(Collectors.joining(generalProperties.getNgsildOrQueryValue())));
                }
            }

            return theQuery;
        }

        // a regex pattern is opaque - it must not go through encodeStringValue's own OR/AND splitting
        if (isRegex) {
            return String.format("%s%s\"%s\"", queryPart.attribute(), queryPart.operator(), queryPart.value());
        }

        return String.format("%s%s%s", queryPart.attribute(), queryPart.operator(),
                encodeValue(queryPart.attribute(), queryPart.value(), queryAttributeType));
    }

    private QueryPart paramsToQueryPart(String parameter, Operator operator) {
        // the operator symbol is split on literally - some symbols (e.g. REGEX's "*=") are not
        // valid regexes on their own and would otherwise throw a PatternSyntaxException
        String[] parameterParts = parameter.split(Pattern.quote(operator.getTmForumOperator().operator()));
        if (parameterParts.length != 2) {
            throw new QueryException(String.format("%s is not a valid %s parameter.",
                    parameter,
                    operator.getTmForumOperator().operator()));
        }
        return new QueryPart(
                parameterParts[0],
                operator.getNgsiLdOperator(),
                parameterParts[1]);
    }

    private QueryPart getQueryFromEquals(String parameter) {

        // equals could also contain a textual operator, f.e. key.gt=value -> key>value
        Optional<Operator> containedOperator = getOperator(parameter);
        if (containedOperator.isEmpty()) {
            // its a plain equals
            return paramsToQueryPart(parameter, Operator.EQUALS);
        }

        QueryPart uncleanedQueryPart = paramsToQueryPart(parameter, Operator.EQUALS);
        String uncleanedAttribute = uncleanedQueryPart.attribute();
        String cleanAttribute = uncleanedAttribute.substring(0,
                uncleanedAttribute.length() - containedOperator.get().getTmForumOperator().textRepresentation()
                        .length());
        return new QueryPart(cleanAttribute, containedOperator.get().getNgsiLdOperator(), uncleanedQueryPart.value());

    }

    private QueryPart parseParameter(String parameter) {

        Operator operator = getOperatorFromParam(parameter);
        return switch (operator) {
            case GREATER_THAN -> paramsToQueryPart(parameter, GREATER_THAN);
            case GREATER_THAN_EQUALS -> paramsToQueryPart(parameter, GREATER_THAN_EQUALS);
            case LESS_THAN_EQUALS -> paramsToQueryPart(parameter, LESS_THAN_EQUALS);
            case LESS_THAN -> paramsToQueryPart(parameter, LESS_THAN);
            case REGEX -> paramsToQueryPart(parameter, REGEX);
            case EQUALS -> getQueryFromEquals(parameter);
        };

    }

    private static Operator getOperatorFromParam(String parameter) {
        if (parameter.contains(GREATER_THAN_EQUALS.getTmForumOperator().operator())) {
            return GREATER_THAN_EQUALS;
        }
        if (parameter.contains(Operator.LESS_THAN_EQUALS.getTmForumOperator().operator())) {
            return Operator.LESS_THAN_EQUALS;
        }
        if (parameter.contains(Operator.REGEX.getTmForumOperator().operator())) {
            return Operator.REGEX;
        }
        if (parameter.contains(GREATER_THAN.getTmForumOperator().operator())) {
            return GREATER_THAN;
        }
        if (parameter.contains(LESS_THAN.getTmForumOperator().operator())) {
            return LESS_THAN;
        }
        return Operator.EQUALS;
    }

    private static NgsiLdAttribute copyAttribute(NgsiLdAttribute attr) {
        return new NgsiLdAttribute(new ArrayList<>(attr.path()), attr.type());
    }

    private static List<List<String>> cartesianProduct(List<List<String>> groups) {
        List<List<String>> result = new ArrayList<>();
        result.add(new ArrayList<>());
        for (List<String> group : groups) {
            List<List<String>> newResult = new ArrayList<>();
            for (List<String> existing : result) {
                for (String item : group) {
                    List<String> newList = new ArrayList<>(existing);
                    newList.add(item);
                    newResult.add(newList);
                }
            }
            result = newResult;
        }
        return result;
    }

    private static class ResolvedCondition {
        final QueryPart queryPart;
        final NgsiLdAttribute attribute;
        final boolean isKnown;

        ResolvedCondition(QueryPart queryPart, NgsiLdAttribute attribute, boolean isKnown) {
            this.queryPart = queryPart;
            this.attribute = attribute;
            this.isKnown = isKnown;
        }
    }

    private static Optional<Operator> getOperator(String partToParse) {
        String[] parts = partToParse.split(Operator.EQUALS.getTmForumOperator().operator());
        return Arrays.stream(Operator.values())
                .filter(operator -> {
                    TMForumOperator tmForumOperator = operator.getTmForumOperator();
                    if (parts[0].endsWith(tmForumOperator.textRepresentation())) {
                        return true;
                    }
                    return false;
                })
                .findAny();
    }
}
