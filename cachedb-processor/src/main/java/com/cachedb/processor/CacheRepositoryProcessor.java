package com.reactor.cachedb.processor;

import com.reactor.cachedb.annotations.CacheColumn;
import com.reactor.cachedb.annotations.CacheCommand;
import com.reactor.cachedb.annotations.CacheEntity;
import com.reactor.cachedb.annotations.CacheGeneratedId;
import com.reactor.cachedb.annotations.CacheId;
import com.reactor.cachedb.annotations.CacheLookup;
import com.reactor.cachedb.annotations.CacheOrder;
import com.reactor.cachedb.annotations.CachePredicate;
import com.reactor.cachedb.annotations.CacheProjectionRecord;
import com.reactor.cachedb.annotations.CacheRelation;
import com.reactor.cachedb.annotations.CacheRepository;
import com.reactor.cachedb.annotations.CacheRepositoryDefaults;
import com.reactor.cachedb.annotations.CacheRouteQuery;
import com.reactor.cachedb.annotations.HotRoute;
import com.reactor.cachedb.annotations.SourceRoute;
import com.reactor.cachedb.annotations.SourceSql;
import com.reactor.cachedb.annotations.WarmRoute;
import com.reactor.cachedb.core.repository.SourceSqlValidator;
import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.MirroredTypeException;
import javax.lang.model.type.PrimitiveType;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;

/** Generates user-owned repository implementations without runtime proxies or query parsing. */
@SupportedAnnotationTypes("com.reactor.cachedb.annotations.CacheRepository")
public final class CacheRepositoryProcessor extends AbstractProcessor {
    private static final String CACHE_DB_REPOSITORY = "com.reactor.cachedb.core.repository.CacheDbRepository";
    private static final String HOT_WINDOW = "com.reactor.cachedb.core.repository.HotWindow";
    private static final String HOT_LOOKUP = "com.reactor.cachedb.core.repository.HotLookup";
    private static final String SOURCE_WINDOW = "com.reactor.cachedb.core.repository.SourceWindow";
    private static final String CURSOR_PAGE = "com.reactor.cachedb.core.repository.CursorPage";
    private static final String WINDOW_REQUEST = "com.reactor.cachedb.core.repository.WindowRequest";
    private static final String WARM_PLAN = "com.reactor.cachedb.starter.CacheWarmPlan";
    private static final String WARM_TARGET = "com.reactor.cachedb.starter.CacheWarmTarget";

    private final Set<String> generated = new LinkedHashSet<>();
    private final Map<String, String> springBeanOwners = new HashMap<>();

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        for (Element element : roundEnv.getElementsAnnotatedWith(CacheRepository.class)) {
            if (!(element instanceof TypeElement repository) || repository.getKind() != ElementKind.INTERFACE) {
                error(element, "@CacheRepository can only be used on an interface");
                continue;
            }
            String qualifiedName = repository.getQualifiedName().toString();
            if (!generated.add(qualifiedName)) {
                continue;
            }
            if (new RepositoryTypeResolver(processingEnv).findSupertype(repository.asType(),
                    "com.reactor.cachedb.spring.data.CacheDbSpringDataRepository") != null) {
                new SpringDataRepositoryGenerator(processingEnv, springBeanOwners).generate(repository);
                continue;
            }
            RepositoryModel model = buildModel(repository);
            if (model != null) {
                if (model.springBean()) {
                    String existingOwner = springBeanOwners.putIfAbsent(model.springBeanName(), qualifiedName);
                    if (existingOwner != null && !existingOwner.equals(qualifiedName)) {
                        error(repository, "Spring repository bean name '" + model.springBeanName()
                                + "' is already used by " + existingOwner
                                + "; set a distinct @CacheRepository.springBeanName");
                        continue;
                    }
                }
                writeSource(model.implementationQualifiedName(), renderImplementation(model), repository);
                writeSource(model.packageName() + "." + model.repositoryName() + "CacheDbRoutes",
                        renderRouteReferences(model), repository);
                if (model.springBean()) {
                    writeSource(model.configurationQualifiedName(), renderSpringConfiguration(model), repository);
                }
            }
        }
        return false;
    }

    private RepositoryModel buildModel(TypeElement repository) {
        TypeElement baseRepository = processingEnv.getElementUtils().getTypeElement(CACHE_DB_REPOSITORY);
        if (baseRepository == null || !processingEnv.getTypeUtils().isAssignable(
                processingEnv.getTypeUtils().erasure(repository.asType()),
                processingEnv.getTypeUtils().erasure(baseRepository.asType()))) {
            error(repository, "@CacheRepository interface must extend CacheDbRepository<Entity, ID>");
            return null;
        }

        CacheRepository annotation = repository.getAnnotation(CacheRepository.class);
        RepositoryDefaultsModel defaults = resolveRepositoryDefaults(repository);
        if (defaults == null) {
            return null;
        }
        TypeMirror entityType = mirroredType(annotation);
        Element entityElement = processingEnv.getTypeUtils().asElement(entityType);
        if (!(entityElement instanceof TypeElement entity)
                || entity.getAnnotation(com.reactor.cachedb.annotations.CacheEntity.class) == null) {
            error(repository, "@CacheRepository.entity must reference an @CacheEntity type");
            return null;
        }
        EntityModel entityModel = resolveEntity(entity);
        if (entityModel == null) {
            return null;
        }
        if (!declaresExpectedRepositoryTypes(repository, entityModel)) {
            return null;
        }

        LinkedHashMap<String, RouteMethod> routeMethods = new LinkedHashMap<>();
        ArrayList<SourceSqlMethod> sourceSqlMethods = new ArrayList<>();
        ArrayList<CommandMethod> commandMethods = new ArrayList<>();
        ArrayList<PatchMethod> patchMethods = new ArrayList<>();
        ArrayList<AggregateMethod> aggregateMethods = new ArrayList<>();
        ArrayList<FacetMethod> facetMethods = new ArrayList<>();
        ArrayList<WarmMethod> warmMethods = new ArrayList<>();
        ArrayList<LookupMethod> lookupMethods = new ArrayList<>();
        LinkedHashMap<String, ProjectionModel> projections = new LinkedHashMap<>();
        LinkedHashSet<String> abstractMethodNames = new LinkedHashSet<>();
        LinkedHashSet<String> routeNames = new LinkedHashSet<>();
        LinkedHashSet<String> warmRouteNames = new LinkedHashSet<>();
        for (Element enclosed : repository.getEnclosedElements()) {
            if (!(enclosed instanceof ExecutableElement method)) {
                continue;
            }
            if (method.getModifiers().contains(Modifier.DEFAULT)
                    || method.getModifiers().contains(Modifier.STATIC)
                    || method.getModifiers().contains(Modifier.PRIVATE)) {
                continue;
            }
            String methodName = method.getSimpleName().toString();
            if (entityModel.fields().values().stream().anyMatch(field -> field.encryption() != null)
                    && method.getAnnotation(SourceSql.class) != null) {
                error(method, "F-3 encryption: opaque @SourceSql is unsupported for encrypted entities"); return null;
            }
            if (!abstractMethodNames.add(methodName)) {
                error(method, "Overloaded abstract repository methods are not supported; use a distinct method name");
                return null;
            }
            if (method.getAnnotation(com.reactor.cachedb.annotations.CachePatch.class) != null) {
                PatchMethod patch = resolvePatchMethod(method, entityModel);
                if (patch == null) return null;
                patchMethods.add(patch);
                continue;
            }
            if (method.getAnnotation(com.reactor.cachedb.annotations.CacheFacet.class) != null) {
                var facet = resolveFacetMethod(method, entityModel);
                if (facet == null) return null;
                facetMethods.add(facet); continue;
            }
            if (method.getAnnotation(com.reactor.cachedb.annotations.CacheAggregate.class) != null || methodName.startsWith("countBy")) {
                var aggregate = resolveAggregateMethod(method, entityModel);
                if (aggregate == null) return null;
                aggregateMethods.add(aggregate); continue;
            }
            CacheLookup lookup = method.getAnnotation(CacheLookup.class);
            if (lookup != null) {
                LookupMethod lookupMethod = resolveLookupMethod(method, lookup, entityModel);
                if (lookupMethod == null) {
                    return null;
                }
                lookupMethods.add(lookupMethod);
                continue;
            }
            SourceSql sourceSql = method.getAnnotation(SourceSql.class);
            if (sourceSql != null) {
                SourceSqlMethod sqlMethod = resolveSourceSqlMethod(method, sourceSql, entityModel);
                if (sqlMethod == null) {
                    return null;
                }
                if (sqlMethod.projection() != null) {
                    projections.putIfAbsent(sqlMethod.projection().typeName(), sqlMethod.projection());
                }
                sourceSqlMethods.add(sqlMethod);
                continue;
            }
            CacheCommand command = method.getAnnotation(CacheCommand.class);
            if (command != null) {
                CommandMethod commandMethod = resolveCommandMethod(method, command, entityModel);
                if (commandMethod == null) {
                    return null;
                }
                commandMethods.add(commandMethod);
                continue;
            }
            WarmRoute warmRoute = method.getAnnotation(WarmRoute.class);
            if (warmRoute != null) {
                WarmMethod warmMethod = resolveWarmMethod(method, warmRoute, defaults);
                if (warmMethod == null) {
                    return null;
                }
                if (!warmRouteNames.add(warmMethod.routeName())) {
                    error(method, "Warm route name is duplicated in this repository: " + warmMethod.routeName());
                    return null;
                }
                warmMethods.add(warmMethod);
                continue;
            }
            HotRoute hotRoute = method.getAnnotation(HotRoute.class);
            SourceRoute sourceRoute = method.getAnnotation(SourceRoute.class);
            CacheRouteQuery query = method.getAnnotation(CacheRouteQuery.class);
            if (hotRoute == null && sourceRoute == null) {
                error(method, "Abstract repository methods must declare @CacheLookup, @HotRoute, @SourceRoute, "
                        + "@SourceSql, @CacheCommand, or @WarmRoute");
                return null;
            }
            if (hotRoute != null && sourceRoute != null) {
                error(method, "A repository method cannot be both @HotRoute and @SourceRoute");
                return null;
            }
            if (query == null) {
                error(method, "@HotRoute and @SourceRoute methods require @CacheRouteQuery");
                return null;
            }
            RouteMethod route = resolveRouteMethod(method, hotRoute, sourceRoute, query, entityModel, defaults);
            if (route == null) {
                return null;
            }
            if (!routeNames.add(route.routeName())) {
                error(method, "Route name is duplicated in this repository: " + route.routeName());
                return null;
            }
            if (route.projection() != null) {
                if (entityModel.fields().values().stream().anyMatch(field -> field.encryption() != null)) {
                    error(method, "F-3 encryption: encrypted entity projections require a protected codec and are unsupported"); return null;
                }
                projections.putIfAbsent(route.projection().typeName(), route.projection());
            }
            routeMethods.put(methodName, route);
        }
        for (int warmIndex = 0; warmIndex < warmMethods.size(); warmIndex++) {
            WarmMethod warm = warmMethods.get(warmIndex);
            RouteMethod source = routeMethods.get(warm.fromMethod());
            if (source == null) {
                error(warm.element(), "@WarmRoute.from does not reference a declared route method: " + warm.fromMethod());
                return null;
            }
            warm = resolveWarmParameters(warm, source);
            if (warm == null) {
                return null;
            }
            warmMethods.set(warmIndex, warm);
            if (source.kind() != RouteKind.HOT) {
                error(warm.element(), "@WarmRoute.from must reference a @HotRoute method");
                return null;
            }
            if (warm.maxRows() > source.hotWindow()) {
                error(warm.element(), "@WarmRoute.maxRows must not exceed the source @HotRoute.hotWindow");
                return null;
            }
            if ((warm.projectionsOnly() || warm.targetParameter() != null) && source.projection() == null) {
                error(warm.element(), "projection-selectable warm requires a projection-backed @HotRoute");
                return null;
            }
            String sourceScope = source.coverageScopeParameter();
            String warmScope = warm.coverageScopeParameter();
            if (!warmScope.isBlank() && !sourceScope.isBlank() && !warmScope.equals(sourceScope)) {
                error(warm.element(), "@WarmRoute coverage scope must match the source @HotRoute coverage scope");
                return null;
            }
        }
        Set<String> warmedRouteMethods = warmMethods.stream()
                .map(WarmMethod::fromMethod)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        for (RouteMethod route : routeMethods.values()) {
            if (route.kind() == RouteKind.HOT
                    && route.population() == HotRoute.Population.DECLARED_WARM
                    && !warmedRouteMethods.contains(route.name())) {
                error(route.element(), "@HotRoute(population=DECLARED_WARM) requires at least one @WarmRoute "
                        + "whose from value references this method");
                return null;
            }
        }

        String packageName = processingEnv.getElementUtils().getPackageOf(repository).getQualifiedName().toString();
        String repositoryName = repository.getSimpleName().toString();
        String configuredSpringBeanName = annotation.springBeanName().trim();
        if (!configuredSpringBeanName.isEmpty() && !isSafeRouteName(configuredSpringBeanName)) {
            error(repository, "@CacheRepository.springBeanName must be a safe non-blank Spring bean name");
            return null;
        }
        String springBeanName = configuredSpringBeanName.isEmpty()
                ? decapitalize(repositoryName)
                : configuredSpringBeanName;
        return new RepositoryModel(
                packageName,
                repositoryName,
                packageName + "." + repositoryName + "CacheDbImplementation",
                packageName + "." + repositoryName + "CacheDbConfiguration",
                annotation.springBean(),
                springBeanName,
                entityModel,
                List.copyOf(routeMethods.values()),
                List.copyOf(sourceSqlMethods),
                List.copyOf(commandMethods),
                List.copyOf(patchMethods),
                List.copyOf(aggregateMethods),
                List.copyOf(facetMethods),
                List.copyOf(warmMethods),
                List.copyOf(lookupMethods),
                List.copyOf(projections.values())
        );
    }

    private RepositoryDefaultsModel resolveRepositoryDefaults(TypeElement repository) {
        CacheRepositoryDefaults annotation = repository.getAnnotation(CacheRepositoryDefaults.class);
        RepositoryDefaultsModel defaults = annotation == null
                ? RepositoryDefaultsModel.standard()
                : new RepositoryDefaultsModel(
                        annotation.hotPopulation(),
                        annotation.hotPageSize(),
                        annotation.hotWindow(),
                        annotation.hotMemoryBudgetBytes(),
                        annotation.hotMaxStalenessSeconds(),
                        annotation.hotStrict(),
                        annotation.sourceMaxRows(),
                        annotation.sourceTimeoutSeconds(),
                        annotation.warmMaxRows()
                );
        if (defaults.hotPageSize() <= 0 || defaults.hotPageSize() > 1_000
                || defaults.hotWindow() < defaults.hotPageSize()
                || defaults.hotWindow() > com.reactor.cachedb.core.query.QuerySpec.MAX_LIMIT) {
            error(repository, "@CacheRepositoryDefaults requires hotPageSize between 1 and 1000 and "
                    + "hotWindow between hotPageSize and " + com.reactor.cachedb.core.query.QuerySpec.MAX_LIMIT);
            return null;
        }
        if (defaults.hotMemoryBudgetBytes() < 0L || defaults.hotMaxStalenessSeconds() <= 0L) {
            error(repository, "@CacheRepositoryDefaults hot memory budget must not be negative and "
                    + "hotMaxStalenessSeconds must be greater than zero");
            return null;
        }
        if (defaults.sourceMaxRows() <= 0 || defaults.sourceMaxRows() > 1_000
                || defaults.sourceTimeoutSeconds() <= 0 || defaults.sourceTimeoutSeconds() > 300
                || defaults.warmMaxRows() <= 0 || defaults.warmMaxRows() > 1_000) {
            error(repository, "@CacheRepositoryDefaults requires sourceMaxRows/warmMaxRows between 1 and 1000 "
                    + "and sourceTimeoutSeconds between 1 and 300");
            return null;
        }
        return defaults;
    }

    private <T> T explicitOrDefault(
            Element element,
            Class<?> annotationType,
            String member,
            T explicitValue,
            T repositoryDefault
    ) {
        String annotationName = annotationType.getCanonicalName();
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            Element annotationElement = mirror.getAnnotationType().asElement();
            if (!(annotationElement instanceof TypeElement type)
                    || !type.getQualifiedName().contentEquals(annotationName)) {
                continue;
            }
            boolean explicitlyDeclared = mirror.getElementValues().keySet().stream()
                    .anyMatch(method -> method.getSimpleName().contentEquals(member));
            return explicitlyDeclared ? explicitValue : repositoryDefault;
        }
        return explicitValue;
    }

    private LookupMethod resolveLookupMethod(
            ExecutableElement method,
            CacheLookup annotation,
            EntityModel entity
    ) {
        TypeMirror itemType = resolveWindowItem(method, HOT_LOOKUP);
        if (itemType == null || !processingEnv.getTypeUtils().isSameType(itemType, entity.type().asType())) {
            error(method, "@CacheLookup method must return HotLookup<" + entity.typeName() + ">");
            return null;
        }
        LinkedHashMap<String, ParameterModel> parameters = parameters(method);
        String idParameter = annotation.idParameter().trim();
        ParameterModel id;
        if (idParameter.isEmpty()) {
            List<ParameterModel> candidates = parameters.values().stream()
                    .filter(parameter -> processingEnv.getTypeUtils().isSameType(
                            parameter.type(), entity.idField().type()))
                    .toList();
            if (candidates.size() != 1) {
                error(method, "@CacheLookup requires exactly one ID-compatible parameter when idParameter is omitted");
                return null;
            }
            id = candidates.get(0);
        } else {
            id = parameters.get(idParameter);
        }
        if (id == null || !processingEnv.getTypeUtils().isSameType(id.type(), entity.idField().type())) {
            error(method, "@CacheLookup idParameter must name a " + entity.idField().typeName() + " parameter");
            return null;
        }
        String relation = annotation.relation().trim();
        String relationLimitParameter = annotation.relationLimitParameter().trim();
        ParameterModel relationLimit = null;
        if (relation.isBlank()) {
            if (!relationLimitParameter.isBlank()) {
                error(method, "@CacheLookup relationLimitParameter requires relation");
                return null;
            }
        } else {
            if (!hasRelation(entity.type(), relation)) {
                error(method, "@CacheLookup relation was not found on entity: " + relation);
                return null;
            }
            if (annotation.relationLimit() <= 0 || annotation.maxRelationRows() <= 0
                    || annotation.relationLimit() > annotation.maxRelationRows()
                    || annotation.maxRelationRows() > 1_000) {
                error(method, "@CacheLookup relation limits must satisfy 1 <= relationLimit <= maxRelationRows <= 1000");
                return null;
            }
            if (!relationLimitParameter.isBlank()) {
                relationLimit = parameters.get(relationLimitParameter);
                if (relationLimit == null || !(relationLimit.typeName().equals("int")
                        || relationLimit.typeName().equals("java.lang.Integer"))) {
                    error(method, "@CacheLookup relationLimitParameter must name an int parameter");
                    return null;
                }
            } else {
                List<ParameterModel> candidates = parameters.values().stream()
                        .filter(parameter -> !parameter.name().equals(id.name()))
                        .filter(parameter -> parameter.typeName().equals("int")
                                || parameter.typeName().equals("java.lang.Integer"))
                        .toList();
                if (candidates.size() > 1) {
                    error(method, "Multiple relation limit candidates require an explicit relationLimitParameter");
                    return null;
                }
                if (candidates.size() == 1) {
                    relationLimit = candidates.get(0);
                }
            }
        }
        Set<String> consumed = new LinkedHashSet<>();
        consumed.add(id.name());
        if (relationLimit != null) consumed.add(relationLimit.name());
        if (!consumed.equals(parameters.keySet())) {
            error(method, "@CacheLookup methods may only declare id and relation-limit parameters");
            return null;
        }
        return new LookupMethod(
                method.getSimpleName().toString(),
                method.getReturnType().toString(),
                List.copyOf(parameters.values()),
                id,
                relation,
                relationLimit,
                annotation.relationLimit(),
                annotation.maxRelationRows()
        );
    }

    private boolean hasRelation(TypeElement entity, String relationName) {
        return entity.getEnclosedElements().stream()
                .anyMatch(element -> element.getKind() == ElementKind.FIELD
                        && element.getSimpleName().contentEquals(relationName)
                        && element.getAnnotation(CacheRelation.class) != null);
    }

    private AggregateMethod resolveAggregateMethod(ExecutableElement method, EntityModel entity) {
        var annotation = method.getAnnotation(com.reactor.cachedb.annotations.CacheAggregate.class);
        String function = annotation == null ? "COUNT" : annotation.function().name();
        String field = annotation == null ? "" : annotation.field();
        if (!field.isBlank()) {
            String selected = field;
            var target = entity.fields().values().stream().filter(value -> value.javaName().equals(selected) || value.columnName().equals(selected)).findFirst().orElse(null);
            if (target != null && target.encryption() != null) {
                error(method, "F-3 encryption: encrypted aggregate fields are forbidden, including COUNT(field)"); return null;
            }
        }
        if (!function.equals("COUNT")) {
            String declared = field;
            var target = entity.fields().values().stream().filter(f -> f.javaName().equals(declared) || f.columnName().equals(declared)).findFirst().orElse(null);
            if (target == null || !Set.of("java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte", "java.lang.Float", "java.lang.Double", "java.math.BigDecimal", "java.math.BigInteger").contains(boxed(target.type()).toString())) {
                error(method, "Numeric aggregate requires a numeric entity field"); return null;
            }
            field = target.columnName();
        }
        var bindings = new LinkedHashMap<String, ParameterModel>();
        var params = parameters(method);
        String name = method.getSimpleName().toString();
        int by = name.indexOf("By");
        String[] predicates = by < 0 ? new String[0] : name.substring(by + 2).split("And", -1);
        if (predicates.length != params.size()) { error(method, "Aggregate parameters must match ByFieldAndField predicates"); return null; }
        int index = 0;
        for (var parameter : params.values()) {
            String predicate = predicates[index++];
            var target = entity.fields().values().stream().filter(f ->
                    (Character.toUpperCase(f.javaName().charAt(0)) + f.javaName().substring(1)).equals(predicate)).findFirst().orElse(null);
            if (target == null || !processingEnv.getTypeUtils().isSameType(boxed(parameter.type()), boxed(target.type()))) {
                error(method, "Unknown aggregate predicate or incompatible parameter type: " + predicate); return null;
            }
            bindings.put(target.columnName(), parameter);
            if (!encryptedEquality(method, target, CachePredicate.Operator.EQ)) return null;
        }
        String result = method.getReturnType().toString();
        boolean valid = result.equals("com.reactor.cachedb.core.query.AggregateResult")
                || function.equals("COUNT") && (result.equals("long") || result.equals("java.lang.Long"))
                || function.equals("AVG") && result.equals("java.util.OptionalDouble")
                || Set.of("SUM", "MIN", "MAX").contains(function) && result.equals("java.math.BigDecimal");
        if (!valid) { error(method, "Aggregate return type does not match function"); return null; }
        return new AggregateMethod(name, result, List.copyOf(params.values()), function, field, bindings);
    }

    private FacetMethod resolveFacetMethod(ExecutableElement method, EntityModel entity) {
        var annotation = method.getAnnotation(com.reactor.cachedb.annotations.CacheFacet.class);
        var group = entity.fields().values().stream().filter(f -> f.javaName().equals(annotation.groupBy()) || f.columnName().equals(annotation.groupBy())).findFirst().orElse(null);
        if (group == null) { error(method, "Facet group must name an indexed entity field"); return null; }
        if (group.encryption() != null) { error(method, "F-3 encryption: encrypted facet groups are forbidden"); return null; }
        var entityElement = processingEnv.getElementUtils().getTypeElement(entity.typeName());
        var index = entityElement.getAnnotation(com.reactor.cachedb.annotations.CacheEntity.class);
        boolean compositeColumn = java.util.Arrays.stream(entityElement.getAnnotationsByType(com.reactor.cachedb.annotations.CacheCompositeIndex.class))
                .flatMap(value -> java.util.stream.Stream.concat(java.util.Arrays.stream(value.columns()),
                        java.util.stream.Stream.of(value.sortBy())))
                .anyMatch(value -> value.equals(group.javaName()) || value.equals(group.columnName()));
        if (!compositeColumn && java.util.Arrays.stream(index.indexedColumns()).noneMatch(value -> value.equals("*") || value.equals(group.javaName()) || value.equals(group.columnName()))) {
            error(method, "Facet group must be an indexed entity field"); return null;
        }
        String function = annotation.function().name(), field = annotation.field();
        if (!field.isBlank()) {
            String name = field;
            var target = entity.fields().values().stream().filter(f -> f.javaName().equals(name) || f.columnName().equals(name)).findFirst().orElse(null);
            if (target == null) { error(method, "Unknown facet aggregate field"); return null; }
            if (target.encryption() != null) { error(method, "F-3 encryption: encrypted facet aggregate fields are forbidden"); return null; }
            if (!function.equals("COUNT") && !Set.of("java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte", "java.lang.Float", "java.lang.Double", "java.math.BigDecimal", "java.math.BigInteger").contains(boxed(target.type()).toString())) {
                error(method, "Numeric facet requires a numeric field"); return null;
            }
            field = target.columnName();
        } else if (!function.equals("COUNT")) { error(method, "Numeric facet requires a field"); return null; }
        String result = method.getReturnType().toString();
        if (!Set.of("java.util.Map<java.lang.String,java.lang.Long>", "java.util.Map<java.lang.String,java.math.BigDecimal>",
                "java.util.Map<java.lang.String,com.reactor.cachedb.core.query.AggregateResult>").contains(result.replace(" ", ""))) {
            error(method, "Facet return type must be Map<String, Long|BigDecimal|AggregateResult>"); return null;
        }
        var params = parameters(method);
        var bindings = new LinkedHashMap<String, ParameterModel>();
        String name = method.getSimpleName().toString(); int by = name.indexOf("By");
        String[] predicates = by < 0 ? new String[0] : name.substring(by + 2).split("And", -1);
        var constants = new ArrayList<String>();
        var variablePredicates = new ArrayList<String>();
        for (String predicate : predicates) {
            boolean constantTrue = predicate.endsWith("True"), constantFalse = predicate.endsWith("False");
            if (constantTrue || constantFalse) {
                String property = predicate.substring(0, predicate.length() - (constantTrue ? 4 : 5));
                var target = entity.fields().values().stream().filter(f ->
                        (Character.toUpperCase(f.javaName().charAt(0)) + f.javaName().substring(1)).equals(property)).findFirst().orElse(null);
                if (target == null || !boxed(target.type()).toString().equals("java.lang.Boolean")) { error(method, "Invalid boolean facet predicate"); return null; }
                constants.add("com.reactor.cachedb.core.query.QueryFilter.eq(" + quote(target.columnName()) + ", " + constantTrue + ")");
                if (!encryptedEquality(method, target, CachePredicate.Operator.EQ)) return null;
            } else variablePredicates.add(predicate);
        }
        if (variablePredicates.size() != params.size()) { error(method, "Facet parameters must match ByFieldAndField predicates"); return null; }
        int position = 0;
        for (var param : params.values()) {
            String predicate = variablePredicates.get(position++);
            var target = entity.fields().values().stream().filter(f ->
                    (Character.toUpperCase(f.javaName().charAt(0)) + f.javaName().substring(1)).equals(predicate)).findFirst().orElse(null);
            if (target == null || !processingEnv.getTypeUtils().isSameType(boxed(param.type()), boxed(target.type()))) {
                error(method, "Invalid facet predicate: " + predicate); return null;
            }
            if (bindings.putIfAbsent(target.columnName(), param) != null) { error(method, "Duplicate facet predicate column"); return null; }
            if (!encryptedEquality(method, target, CachePredicate.Operator.EQ)) return null;
        }
        return new FacetMethod(name, result, List.copyOf(params.values()), function, field, group.columnName(), bindings, List.copyOf(constants));
    }

    private PatchMethod resolvePatchMethod(ExecutableElement method, EntityModel entity) {
        var parameters = parameters(method);
        ParameterModel id = null;
        var columns = new LinkedHashMap<String, ParameterModel>();
        var deltas = new LinkedHashMap<String, com.reactor.cachedb.annotations.CacheDelta>();
        for (var parameter : method.getParameters()) {
            ParameterModel value = parameters.get(parameter.getSimpleName().toString());
            if (parameter.getAnnotation(CacheId.class) != null) {
                if (id != null || !processingEnv.getTypeUtils().isSameType(boxed(value.type()), boxed(entity.idField().type()))) {
                    error(parameter, "PATCH requires exactly one @CacheId parameter with the entity ID type");
                    return null;
                }
                id = value;
                continue;
            }
            var annotation = parameter.getAnnotation(CacheColumn.class);
            var delta = parameter.getAnnotation(com.reactor.cachedb.annotations.CacheDelta.class);
            var set = parameter.getAnnotation(com.reactor.cachedb.annotations.CacheSet.class);
            if (delta != null && (annotation != null || set != null)) {
                error(parameter, "Use one of @CacheDelta, @CacheSet or @CacheColumn"); return null;
            }
            String name = delta != null && !delta.value().isBlank() ? delta.value()
                    : set != null && !set.value().isBlank() ? set.value()
                    : annotation == null ? value.name() : annotation.value();
            FieldModel field = entity.fields().values().stream()
                    .filter(candidate -> candidate.javaName().equals(name) || candidate.columnName().equals(name)).findFirst().orElse(null);
            if (field == null || field.id() || field.columnName().equals("entity_version")
                    || protectedPatchColumn(entity.type(), field.javaName())
                    || !processingEnv.getTypeUtils().isSameType(boxed(value.type()), boxed(field.type()))) {
                error(parameter, "Invalid @CacheColumn PATCH name or type: " + name);
                return null;
            }
            if (delta != null) {
                String type = boxed(field.type()).toString();
                if (field.encryption() != null) { error(parameter, "F-3 encryption: arithmetic deltas on encrypted fields are forbidden"); return null; }
                if (delta.min() > delta.max() || !Set.of("java.lang.Integer", "java.lang.Long", "java.lang.Double", "java.math.BigDecimal").contains(type)) {
                    error(parameter, "@CacheDelta needs int, long, double or BigDecimal and min <= max"); return null;
                }
                deltas.put(field.columnName(), delta);
            }
            if (columns.put(field.columnName(), value) != null) {
                error(parameter, "Duplicate PATCH column: " + name);
                return null;
            }
        }
        String result = method.getReturnType().toString();
        if (id == null || columns.isEmpty() || !(isWriteReceipt(method.getReturnType(), entity)
                || result.equals("boolean") || result.equals("void") || result.equals(entity.typeName()))) {
            error(method, "PATCH needs @CacheId, changed columns and WriteReceipt, boolean, entity or void return");
            return null;
        }
        return new PatchMethod(method.getSimpleName().toString(), result, List.copyOf(parameters.values()), id, Map.copyOf(columns), Map.copyOf(deltas));
    }

    private boolean protectedPatchColumn(TypeElement entity, String field) {
        for (var element : entity.getEnclosedElements())
            if (element.getSimpleName().contentEquals(field)
                    && (element.getAnnotation(com.reactor.cachedb.annotations.CacheVersion.class) != null
                    || element.getAnnotation(com.reactor.cachedb.annotations.CacheSoftDelete.class) != null)) return true;
        return false;
    }

    private CommandMethod resolveCommandMethod(
            ExecutableElement method,
            CacheCommand annotation,
            EntityModel entity
    ) {
        LinkedHashMap<String, ParameterModel> parameters = parameters(method);
        if (annotation.maxBatchSize() <= 0 || annotation.maxBatchSize() > 10_000) {
            error(method, "@CacheCommand.maxBatchSize must be between 1 and 10000");
            return null;
        }
        if (annotation.acknowledgement() == CacheCommand.Acknowledgement.SQL_DURABLE
                && annotation.durabilityTimeoutMillis() <= 0) {
            error(method, "SQL_DURABLE commands require durabilityTimeoutMillis > 0");
            return null;
        }
        ParameterModel primary;
        ParameterModel expectedVersion = null;
        switch (annotation.operation()) {
            case SAVE -> {
                primary = parameters.get(annotation.entityParameter());
                if (primary == null || !processingEnv.getTypeUtils().isSameType(primary.type(), entity.type().asType())) {
                    error(method, "SAVE command entityParameter must name a " + entity.typeName() + " parameter");
                    return null;
                }
                String expectedName = annotation.expectedVersionParameter().trim();
                if (!expectedName.isEmpty()) {
                    expectedVersion = parameters.get(expectedName);
                    if (expectedVersion == null || !(expectedVersion.typeName().equals("long")
                            || expectedVersion.typeName().equals("java.lang.Long"))) {
                        error(method, "expectedVersionParameter must name a long parameter");
                        return null;
                    }
                }
                if (!isWriteReceipt(method.getReturnType(), entity)) {
                    error(method, "SAVE command must return WriteReceipt<Entity, ID>");
                    return null;
                }
            }
            case DELETE_BY_ID -> {
                primary = parameters.get(annotation.idParameter());
                if (primary == null || !processingEnv.getTypeUtils().isSameType(primary.type(), entity.idField().type())) {
                    error(method, "DELETE_BY_ID idParameter must name a " + entity.idField().typeName() + " parameter");
                    return null;
                }
                if (!isWriteReceipt(method.getReturnType(), entity)) {
                    error(method, "DELETE_BY_ID command must return WriteReceipt<Entity, ID>");
                    return null;
                }
            }
            case SAVE_ALL -> {
                primary = parameters.get(annotation.entityParameter());
                if (primary == null || !isCollectionOf(primary.type(), entity.type().asType())) {
                    error(method, "SAVE_ALL entityParameter must name a Collection<Entity> parameter");
                    return null;
                }
                if (!isReceiptList(method.getReturnType(), entity)) {
                    error(method, "SAVE_ALL command must return List<WriteReceipt<Entity, ID>>");
                    return null;
                }
            }
            default -> throw new IllegalStateException("Unsupported command operation " + annotation.operation());
        }
        LinkedHashSet<String> consumed = new LinkedHashSet<>();
        consumed.add(primary.name());
        if (expectedVersion != null) consumed.add(expectedVersion.name());
        if (!consumed.equals(parameters.keySet())) {
            error(method, "Every @CacheCommand parameter must be referenced by its command contract");
            return null;
        }
        return new CommandMethod(
                method.getSimpleName().toString(),
                method.getReturnType().toString(),
                List.copyOf(parameters.values()),
                primary,
                expectedVersion,
                annotation.operation(),
                annotation.acknowledgement(),
                annotation.maxBatchSize(),
                annotation.durabilityTimeoutMillis()
        );
    }

    private boolean isWriteReceipt(TypeMirror type, EntityModel entity) {
        if (!(type instanceof DeclaredType declared)
                || !processingEnv.getTypeUtils().erasure(type).toString()
                .equals("com.reactor.cachedb.core.model.WriteReceipt")
                || declared.getTypeArguments().size() != 2) {
            return false;
        }
        return processingEnv.getTypeUtils().isSameType(declared.getTypeArguments().get(0), entity.type().asType())
                && processingEnv.getTypeUtils().isSameType(
                        boxed(declared.getTypeArguments().get(1)), boxed(entity.idField().type()));
    }

    private boolean isCollectionOf(TypeMirror type, TypeMirror itemType) {
        TypeElement collection = processingEnv.getElementUtils().getTypeElement("java.util.Collection");
        if (!(type instanceof DeclaredType declared)
                || collection == null
                || !processingEnv.getTypeUtils().isAssignable(
                        processingEnv.getTypeUtils().erasure(type),
                        processingEnv.getTypeUtils().erasure(collection.asType()))
                || declared.getTypeArguments().size() != 1) {
            return false;
        }
        return processingEnv.getTypeUtils().isSameType(declared.getTypeArguments().get(0), itemType);
    }

    private boolean isReceiptList(TypeMirror type, EntityModel entity) {
        TypeElement list = processingEnv.getElementUtils().getTypeElement("java.util.List");
        if (!(type instanceof DeclaredType declared)
                || list == null
                || !processingEnv.getTypeUtils().isSameType(
                        processingEnv.getTypeUtils().erasure(type),
                        processingEnv.getTypeUtils().erasure(list.asType()))
                || declared.getTypeArguments().size() != 1) {
            return false;
        }
        return isWriteReceipt(declared.getTypeArguments().get(0), entity);
    }

    private SourceSqlMethod resolveSourceSqlMethod(
            ExecutableElement method,
            SourceSql annotation,
            EntityModel entity
    ) {
        TypeMirror itemType = resolveWindowItem(method, SOURCE_WINDOW);
        if (itemType == null) {
            return null;
        }
        TypeMirror projectionType = mirroredProjection(annotation);
        ProjectionModel projection = null;
        if (!projectionType.toString().equals(Void.class.getCanonicalName())) {
            projection = resolveProjection(method, projectionType, entity);
            if (projection == null || !processingEnv.getTypeUtils().isSameType(itemType, projectionType)) {
                error(method, "Source SQL window item type must match the declared projection type");
                return null;
            }
        } else if (!processingEnv.getTypeUtils().isSameType(itemType, entity.type().asType())) {
            error(method, "Source SQL entity window item type must be " + entity.typeName());
            return null;
        }

        String sql = annotation.value() == null ? "" : annotation.value().strip();
        try {
            sql = SourceSqlValidator.requireReadOnly(sql);
        } catch (IllegalArgumentException invalidSql) {
            error(method, "@SourceSql must contain one bounded read-only SELECT/WITH statement: "
                    + invalidSql.getMessage());
            return null;
        }
        if (annotation.maxRows() <= 0 || annotation.maxRows() > 10_000) {
            error(method, "@SourceSql.maxRows must be between 1 and 10000");
            return null;
        }
        if (annotation.queryTimeoutSeconds() <= 0 || annotation.queryTimeoutSeconds() > 300) {
            error(method, "@SourceSql.queryTimeoutSeconds must be between 1 and 300");
            return null;
        }

        LinkedHashMap<String, ParameterModel> parameters = parameters(method);
        ArrayList<ParameterModel> bindings = new ArrayList<>();
        for (String name : annotation.parameters()) {
            ParameterModel parameter = parameters.get(name);
            if (parameter == null) {
                error(method, "@SourceSql parameter was not found: " + name);
                return null;
            }
            bindings.add(parameter);
        }
        if (SourceSqlValidator.placeholderCount(sql) != bindings.size()) {
            error(method, "@SourceSql placeholder count must match parameters");
            return null;
        }
        LinkedHashSet<String> boundNames = new LinkedHashSet<>();
        bindings.forEach(binding -> boundNames.add(binding.name()));
        if (!boundNames.equals(parameters.keySet())) {
            error(method, "Every @SourceSql method parameter must be referenced by @SourceSql.parameters");
            return null;
        }
        return new SourceSqlMethod(
                method.getSimpleName().toString(),
                method.getReturnType().toString(),
                List.copyOf(parameters.values()),
                List.copyOf(bindings),
                sql,
                annotation.maxRows(),
                annotation.queryTimeoutSeconds(),
                projection
        );
    }

    private boolean declaresExpectedRepositoryTypes(TypeElement repository, EntityModel entity) {
        DeclaredType declared = new RepositoryTypeResolver(processingEnv)
                .findSupertype(repository.asType(), CACHE_DB_REPOSITORY);
        if (declared == null) {
            error(repository, "@CacheRepository must extend CacheDbRepository<Entity, ID>, directly or through a base interface");
            return false;
        }
        List<? extends TypeMirror> arguments = declared.getTypeArguments();
        if (arguments.size() != 2
                || !processingEnv.getTypeUtils().isSameType(arguments.get(0), entity.type().asType())
                || !processingEnv.getTypeUtils().isSameType(arguments.get(1), entity.idField().type())) {
            error(repository, "CacheDbRepository generic types must match @CacheRepository.entity and its @CacheId");
            return false;
        }
        return true;
    }

    private EntityModel resolveEntity(TypeElement entity) {
        LinkedHashMap<String, FieldModel> fields = new LinkedHashMap<>();
        FieldModel id = null;
        if (entity.getKind() == ElementKind.RECORD) {
            for (RecordComponentElement component : entity.getRecordComponents()) {
                FieldModel field = resolveField(component, component.asType());
                if (field == null) continue;
                fields.put(field.javaName(), field);
                if (field.id()) id = uniqueId(entity, id, field);
            }
        } else {
            for (Element enclosed : entity.getEnclosedElements()) {
                if (!(enclosed instanceof VariableElement fieldElement) || enclosed.getKind() != ElementKind.FIELD) {
                    continue;
                }
                FieldModel field = resolveField(fieldElement, fieldElement.asType());
                if (field == null) continue;
                fields.put(field.javaName(), field);
                if (field.id()) id = uniqueId(entity, id, field);
            }
        }
        if (id == null) {
            error(entity, "@CacheEntity used by a repository must define one @CacheId");
            return null;
        }
        String packageName = processingEnv.getElementUtils().getPackageOf(entity).getQualifiedName().toString();
        return new EntityModel(
                entity,
                entity.getQualifiedName().toString(),
                packageName + "." + entity.getSimpleName() + "CacheBinding",
                id,
                Map.copyOf(fields)
        );
    }

    private FieldModel uniqueId(TypeElement entity, FieldModel current, FieldModel candidate) {
        if (current != null) {
            error(entity, "Only one @CacheId is supported by a repository entity");
            return current;
        }
        return candidate;
    }

    private FieldModel resolveField(Element element, TypeMirror type) {
        CacheId cacheId = element.getAnnotation(CacheId.class);
        CacheColumn cacheColumn = element.getAnnotation(CacheColumn.class);
        CacheGeneratedId generatedId = element.getAnnotation(CacheGeneratedId.class);
        if (generatedId != null && cacheId == null) {
            error(element, "@CacheGeneratedId may only be declared on @CacheId");
            return null;
        }
        if (cacheId == null && cacheColumn == null) {
            return null;
        }
        String column = cacheId != null ? cacheId.column() : cacheColumn.value();
        if (column == null || !column.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            error(element, "Persisted column must be a safe SQL identifier: " + column);
            return null;
        }
        GeneratedIdModel generated = generatedId == null ? null : resolveGeneratedId(element, type, generatedId);
        if (generatedId != null && generated == null) {
            return null;
        }
        return new FieldModel(element.getSimpleName().toString(), column, type, cacheId != null, generated,
                element.getAnnotation(com.reactor.cachedb.annotations.CacheEncrypted.class));
    }

    private GeneratedIdModel resolveGeneratedId(Element element, TypeMirror type, CacheGeneratedId annotation) {
        String typeName = type.toString();
        switch (annotation.value()) {
            case UUID -> {
                if (!typeName.equals("java.util.UUID")) {
                    error(element, "@CacheGeneratedId(UUID) requires java.util.UUID");
                    return null;
                }
            }
            case ULID -> {
                if (!typeName.equals("java.lang.String")) {
                    error(element, "@CacheGeneratedId(ULID) requires java.lang.String");
                    return null;
                }
            }
            case SEQUENCE -> {
                if (!typeName.equals("java.lang.Long")) {
                    error(element, "@CacheGeneratedId(SEQUENCE) requires nullable java.lang.Long");
                    return null;
                }
                if (annotation.allocationSize() <= 0 || annotation.allocationSize() > 10_000) {
                    error(element, "@CacheGeneratedId allocationSize must be between 1 and 10000");
                    return null;
                }
                if (!annotation.sequence().isBlank()
                        && !annotation.sequence().matches("[A-Za-z0-9_.:-]+")) {
                    error(element, "@CacheGeneratedId sequence contains unsafe characters");
                    return null;
                }
            }
        }
        return new GeneratedIdModel(annotation.value(), annotation.sequence().trim(), annotation.allocationSize());
    }

    private RouteMethod resolveRouteMethod(
            ExecutableElement method,
            HotRoute hotRoute,
            SourceRoute sourceRoute,
            CacheRouteQuery query,
            EntityModel entity,
            RepositoryDefaultsModel defaults
    ) {
        RouteKind kind = hotRoute != null ? RouteKind.HOT : RouteKind.SOURCE;
        String routeName = hotRoute != null ? hotRoute.value() : sourceRoute.value();
        if (!isSafeRouteName(routeName)) {
            error(method, "Route name must match [A-Za-z0-9][A-Za-z0-9._:-]*");
            return null;
        }
        String expectedContainer = kind == RouteKind.HOT ? HOT_WINDOW : SOURCE_WINDOW;
        RouteReturn routeReturn = resolveRouteReturn(method, expectedContainer);
        if (routeReturn == null) {
            return null;
        }
        TypeMirror itemType = routeReturn.itemType();

        TypeMirror projectionType = hotRoute != null ? mirroredProjection(hotRoute) : mirroredProjection(sourceRoute);
        ProjectionModel projection = null;
        if (!projectionType.toString().equals(Void.class.getCanonicalName())) {
            projection = resolveProjection(method, projectionType, entity);
            if (projection == null) return null;
            if (!processingEnv.getTypeUtils().isSameType(itemType, projectionType)) {
                error(method, "Route window item type must match the declared projection type");
                return null;
            }
        } else if (!processingEnv.getTypeUtils().isSameType(itemType, entity.type().asType())) {
            error(method, "Entity route window item type must be " + entity.typeName());
            return null;
        }

        LinkedHashMap<String, ParameterModel> parameters = parameters(method);
        QueryModel queryModel = resolveQuery(method, query, parameters, entity);
        if (queryModel == null) return null;
        if (!queryModel.redisCompositeIndex().isEmpty() && (kind != RouteKind.HOT || projection != null)) {
            error(method, "Redis lexical seek is supported only for entity @HotRoute methods, not source/projection routes");
            return null;
        }
        String coverageScopeParameter = hotRoute == null ? "" : hotRoute.coverageScopeParameter().trim();
        if (!coverageScopeParameter.isEmpty() && !parameters.containsKey(coverageScopeParameter)) {
            error(method, "coverageScopeParameter does not name a method parameter: " + coverageScopeParameter);
            return null;
        }
        if (!coverageScopeParameter.isEmpty()
                && !validateCoverageScope(method, queryModel, coverageScopeParameter)) {
            return null;
        }
        int hotPageSize = hotRoute == null ? 0 : explicitOrDefault(
                method, HotRoute.class, "pageSize", hotRoute.pageSize(), defaults.hotPageSize());
        int hotWindow = hotRoute == null ? 0 : explicitOrDefault(
                method, HotRoute.class, "hotWindow", hotRoute.hotWindow(), defaults.hotWindow());
        long hotMemoryBudgetBytes = hotRoute == null ? 0L : explicitOrDefault(
                method, HotRoute.class, "memoryBudgetBytes", hotRoute.memoryBudgetBytes(), defaults.hotMemoryBudgetBytes());
        long hotMaxStalenessSeconds = hotRoute == null ? 0L : explicitOrDefault(
                method, HotRoute.class, "maxStalenessSeconds", hotRoute.maxStalenessSeconds(), defaults.hotMaxStalenessSeconds());
        boolean hotStrict = hotRoute != null && explicitOrDefault(
                method, HotRoute.class, "strict", hotRoute.strict(), defaults.hotStrict());
        HotRoute.Population hotPopulation = hotRoute == null
                ? HotRoute.Population.ON_DEMAND
                : explicitOrDefault(method, HotRoute.class, "population", hotRoute.population(), defaults.hotPopulation());
        if (hotRoute != null) {
            if (hotPageSize <= 0 || hotPageSize > 1_000
                    || hotWindow < hotPageSize
                    || hotWindow > com.reactor.cachedb.core.query.QuerySpec.MAX_LIMIT) {
                error(method, "@HotRoute requires pageSize between 1 and 1000 and hotWindow between pageSize and "
                        + com.reactor.cachedb.core.query.QuerySpec.MAX_LIMIT);
                return null;
            }
            if (hotMemoryBudgetBytes < 0L) {
                error(method, "@HotRoute.memoryBudgetBytes must not be negative");
                return null;
            }
            if (hotMaxStalenessSeconds <= 0L) {
                error(method, "@HotRoute.maxStalenessSeconds must be greater than zero");
                return null;
            }
            if (routeReturn.pageReturn() && !hotStrict) {
                error(method, "A @HotRoute returning CursorPage<T> requires strict=true so partial coverage cannot be hidden");
                return null;
            }
        }
        int maxRows = sourceRoute == null
                ? hotWindow
                : explicitOrDefault(method, SourceRoute.class, "maxRows", sourceRoute.maxRows(), defaults.sourceMaxRows());
        if (maxRows <= 0 || (sourceRoute != null && maxRows > 1_000)) {
            error(method, sourceRoute == null
                    ? "Route max rows must be greater than zero"
                    : "@SourceRoute.maxRows must be between 1 and 1000");
            return null;
        }
        int queryTimeoutSeconds = sourceRoute == null ? 0 : explicitOrDefault(
                method, SourceRoute.class, "timeoutSeconds", sourceRoute.timeoutSeconds(), defaults.sourceTimeoutSeconds());
        if (sourceRoute != null && (queryTimeoutSeconds <= 0 || queryTimeoutSeconds > 300)) {
            error(method, "@SourceRoute.timeoutSeconds must be between 1 and 300");
            return null;
        }
        return new RouteMethod(
                method,
                method.getSimpleName().toString(),
                method.getReturnType().toString(),
                routeReturn.pageReturn(),
                kind,
                routeName.trim(),
                List.copyOf(parameters.values()),
                queryModel,
                projection,
                hotPageSize,
                hotWindow,
                maxRows,
                queryTimeoutSeconds,
                hotMemoryBudgetBytes,
                coverageScopeParameter,
                hotRoute == null ? 0L : Math.max(1L, hotMaxStalenessSeconds),
                hotStrict,
                hotPopulation
        );
    }

    private boolean validateCoverageScope(
            ExecutableElement method,
            QueryModel query,
            String coverageScopeParameter
    ) {
        if (query.groups().isEmpty()) {
            error(method, "coverageScopeParameter requires an EQ predicate in the route query: "
                    + coverageScopeParameter);
            return false;
        }
        String scopedField = null;
        for (List<PredicateModel> group : query.groups()) {
            List<PredicateModel> matches = group.stream()
                    .filter(predicate -> predicate.parameter().equals(coverageScopeParameter))
                    .filter(predicate -> predicate.operator() == CachePredicate.Operator.EQ)
                    .toList();
            if (matches.size() != 1) {
                error(method, "coverageScopeParameter must be used by exactly one EQ predicate in every query group: "
                        + coverageScopeParameter);
                return false;
            }
            String candidateField = matches.get(0).field().javaName();
            if (scopedField == null) {
                scopedField = candidateField;
            } else if (!scopedField.equals(candidateField)) {
                error(method, "coverageScopeParameter must constrain the same field in every query group: "
                        + coverageScopeParameter);
                return false;
            }
        }
        return true;
    }

    private boolean encryptedEquality(Element method, FieldModel field, CachePredicate.Operator operator) {
        var protection = field.encryption();
        if (protection == null) return true;
        if (!protection.blindIndex() || operator != CachePredicate.Operator.EQ) {
            error(method, "F-3 encryption: encrypted predicates require blindIndex=true and EQ only"); return false;
        }
        if (method.getAnnotation(SourceRoute.class) != null
                && protection.scope() == com.reactor.cachedb.annotations.EncryptionScope.REDIS_AND_SOURCE) {
            error(method, "F-3 encryption: randomized encrypted SQL columns cannot implement source predicates"); return false;
        }
        return true;
    }

    private QueryModel resolveQuery(
            ExecutableElement method,
            CacheRouteQuery annotation,
            Map<String, ParameterModel> parameters,
            EntityModel entity
    ) {
        LinkedHashMap<Integer, List<PredicateModel>> groups = new LinkedHashMap<>();
        for (CachePredicate predicate : annotation.predicates()) {
            FieldModel field = entity.fields().get(predicate.field());
            if (field == null) {
                error(method, "@CachePredicate field does not exist or is not persisted: " + predicate.field());
                return null;
            }
            if (predicate.group() < 0) {
                error(method, "@CachePredicate group must not be negative");
                return null;
            }
            String parameter = predicate.parameter().trim();
            if (!encryptedEquality(method, field, predicate.operator())) return null;
            List<String> constants = List.of(predicate.constants());
            if (parameter.isEmpty() && constants.isEmpty()) {
                ParameterModel inferred = parameters.get(field.javaName());
                if (inferred != null && isPredicateParameterCompatible(field, predicate.operator(), inferred)) {
                    parameter = inferred.name();
                }
            }
            if (parameter.isEmpty() == constants.isEmpty()) {
                error(method, "@CachePredicate must declare exactly one of parameter or constants for "
                        + predicate.field() + "; parameter may be omitted only when a compatible method parameter "
                        + "has the same name as the field");
                return null;
            }
            if (!parameter.isEmpty()) {
                ParameterModel resolved = parameters.get(parameter);
                if (resolved == null) {
                    error(method, "@CachePredicate parameter was not found: " + parameter);
                    return null;
                }
                if (!isPredicateParameterCompatible(field, predicate.operator(), resolved)) {
                    error(method, "@CachePredicate parameter type is incompatible with " + field.javaName()
                            + " (" + field.typeName() + "): " + resolved.typeName());
                    return null;
                }
            } else if (!areConstantsCompatible(field, predicate.constantType())) {
                error(method, "@CachePredicate constantType " + predicate.constantType()
                        + " is incompatible with " + field.javaName() + " (" + field.typeName() + ")");
                return null;
            } else if (!areConstantValuesValid(constants, predicate.constantType())) {
                error(method, "@CachePredicate contains an invalid " + predicate.constantType() + " constant");
                return null;
            }
            if (predicate.operator() != CachePredicate.Operator.IN && constants.size() > 1) {
                error(method, "Only IN predicates may declare multiple constants");
                return null;
            }
            groups.computeIfAbsent(predicate.group(), ignored -> new ArrayList<>()).add(new PredicateModel(
                    field,
                    predicate.operator(),
                    parameter,
                    constants,
                    predicate.constantType()
            ));
        }
        String redisIndex = annotation.redisCompositeIndex().trim();
        String redisScoreParameter = "";
        String redisIdParameter = "";
        if (annotation.redisLexicalIdTie() != !redisIndex.isEmpty()) {
            error(method, "redisLexicalIdTie=true and an explicit redisCompositeIndex name must be declared together");
            return null;
        }
        if (annotation.redisLexicalIdTie()) {
            var declarations = entity.type().getAnnotationsByType(com.reactor.cachedb.annotations.CacheCompositeIndex.class);
            var index = java.util.Arrays.stream(declarations).filter(item -> item.name().equals(redisIndex)).findFirst().orElse(null);
            if (index == null || index.sortBy().isBlank()) {
                error(method, "Redis lexical seek requires a named @CacheCompositeIndex with sortBy: " + redisIndex);
                return null;
            }
            FieldModel score = entity.fields().values().stream()
                    .filter(field -> field.javaName().equals(index.sortBy()) || field.columnName().equals(index.sortBy()))
                    .findFirst().orElse(null);
            if (score == null || !com.reactor.cachedb.core.query.RedisLexicalScoreContract.attestableType(score.typeName())) {
                error(method, "Redis lexical seek requires a lossless score type: byte/short/int/LocalDate or exact Long v4; "
                        + "float/double/BigDecimal and sub-millisecond/offset time types require logical bounded sorting");
                return null;
            }
            CacheOrder[] orders = annotation.orderBy();
            if (orders.length < 1 || orders.length > 2 || !orders[0].field().equals(score.javaName())
                    || orders.length == 2 && (!orders[1].field().equals(entity.idField().javaName())
                    || orders[1].direction() != orders[0].direction())) {
                error(method, "Redis lexical seek requires sortBy followed optionally by the ID in the same direction");
                return null;
            }
            if (groups.size() > 1 || !groups.isEmpty() && !groups.containsKey(0) || annotation.explicitDisjunction()) {
                error(method, "Redis lexical seek requires one bounded AND predicate group (0), never OR");
                return null;
            }
            var predicates = groups.getOrDefault(0, List.of());
            for (String column : index.columns()) {
                FieldModel prefix = entity.fields().values().stream()
                        .filter(field -> field.javaName().equals(column) || field.columnName().equals(column)).findFirst().orElse(null);
                if (prefix == null || predicates.stream().noneMatch(item -> item.field().equals(prefix)
                        && item.operator() == CachePredicate.Operator.EQ)) {
                    error(method, "Redis lexical seek requires EQ for every composite prefix column: " + column);
                    return null;
                }
            }
            var indexed = new java.util.HashSet<String>();
            for (String field : entity.type().getAnnotation(CacheEntity.class).indexedColumns()) indexed.add(field);
            if (indexed.contains("*")) for (FieldModel field : entity.fields().values()) {
                indexed.add(field.javaName()); indexed.add(field.columnName());
            }
            indexed.addAll(List.of(index.columns()));
            indexed.add(score.javaName()); indexed.add(score.columnName());
            indexed.add(entity.idField().javaName()); indexed.add(entity.idField().columnName());
            for (var predicate : predicates) {
                if (!indexed.contains(predicate.field().javaName()) && !indexed.contains(predicate.field().columnName())) {
                    error(method, "Redis lexical seek predicate is not indexed: " + predicate.field().javaName());
                    return null;
                }
                if (predicate.operator() != CachePredicate.Operator.EQ
                        && (!predicate.field().equals(score) || predicate.operator() != CachePredicate.Operator.GT
                        && predicate.operator() != CachePredicate.Operator.GTE && predicate.operator() != CachePredicate.Operator.LT
                        && predicate.operator() != CachePredicate.Operator.LTE)) {
                    error(method, "Redis lexical seek supports EQ predicates and typed ranges on sortBy only: "
                            + predicate.field().javaName() + "/" + predicate.operator());
                    return null;
                }
            }
            var seeks = annotation.seek();
            if (seeks.length != 0 && seeks.length != 2) {
                error(method, "Redis lexical @CacheSeek requires exactly score and ID components, or a WindowRequest cursor");
                return null;
            }
            if (seeks.length == 2) {
                boolean longScore = com.reactor.cachedb.core.query.RedisLexicalScoreContract.long53Type(score.typeName());
                String scoreParameterType = longScore ? "java.lang.Long" : "java.lang.Double";
                var a = parameters.get(seeks[0].param());
                var b = parameters.get(seeks[1].param());
                var direction = orders[0].direction() == CacheOrder.Direction.DESC
                        ? CachePredicate.Operator.LT : CachePredicate.Operator.GT;
                if (!seeks[0].field().equals(score.javaName()) || !seeks[1].field().equals(entity.idField().javaName())
                        || a == null || b == null || a.equals(b) || !a.typeName().equals(scoreParameterType)
                        || !b.typeName().equals("java.lang.String") || seeks[0].direction() != direction
                        || seeks[1].direction() != direction) {
                    error(method, "Redis lexical @CacheSeek needs nullable " + (longScore ? "Long value" : "Double score")
                            + " and String ID parameters in sortBy/ID order with GT/ASC or LT/DESC; "
                            + "typed-ID parameters are not interchangeable");
                    return null;
                }
                redisScoreParameter = a.name(); redisIdParameter = b.name();
            }
        }
        if (!annotation.redisLexicalIdTie() && annotation.seek().length > 0) {
            var seeks = annotation.seek();
            if (seeks.length > 4 || groups.size() > 1 || !groups.isEmpty() && !groups.containsKey(0)) {
                error(method, "@CacheSeek supports at most four fields and one shared predicate group (0)");
                return null;
            }
            List<PredicateModel> base = List.copyOf(groups.getOrDefault(0, List.of()));
            List<FieldModel> fields = new ArrayList<>();
            Set<String> names = new java.util.HashSet<>();
            for (int i = 0; i < seeks.length; i++) {
                var seek = seeks[i];
                FieldModel field = entity.fields().get(seek.field());
                ParameterModel parameter = parameters.get(seek.param());
                if (field != null && field.encryption() != null) { error(method, "F-3 encryption: encrypted seek fields are forbidden"); return null; }
                CacheOrder[] orders = annotation.orderBy();
                boolean descendingTie = orders.length > 0 && orders[orders.length - 1].direction() == CacheOrder.Direction.DESC;
                boolean idTie = i == orders.length && seek.field().equals(entity.idField().javaName())
                        && descendingTie == (seek.direction() == CachePredicate.Operator.LT);
                boolean matchesSort = i < orders.length && orders[i].field().equals(seek.field())
                        && (orders[i].direction() == CacheOrder.Direction.DESC) == (seek.direction() == CachePredicate.Operator.LT);
                if (field == null || !names.add(seek.field()) || parameter == null
                        || seek.direction() != CachePredicate.Operator.LT && seek.direction() != CachePredicate.Operator.GT
                        || !isPredicateParameterCompatible(field, seek.direction(), parameter) || !matchesSort && !idTie) {
                    error(method, "@CacheSeek requires distinct persisted sort fields, compatible parameters and LT/DESC or GT/ASC order");
                    return null;
                }
                fields.add(field);
            }
            if (!fields.get(fields.size()-1).javaName().equals(entity.idField().javaName())) {
                error(method, "@CacheSeek must end with the unique entity ID tie-breaker");
                return null;
            }
            groups.clear();
            for (int branch = 0; branch < seeks.length; branch++) {
                List<PredicateModel> predicates = new ArrayList<>(base);
                for (int component = 0; component <= branch; component++) predicates.add(new PredicateModel(
                        fields.get(component), component == branch ? seeks[component].direction() : CachePredicate.Operator.EQ,
                        seeks[component].param(), List.of(), CachePredicate.ConstantType.STRING));
                groups.put(branch, predicates);
            }
        }
        if (groups.size() > 1 && !annotation.explicitDisjunction() && annotation.seek().length == 0) {
            error(method, "@CacheRouteQuery predicates use multiple groups, which are ORed. "
                    + "Set explicitDisjunction=true to confirm this route widening explicitly");
            return null;
        }

        ArrayList<SortModel> sorts = new ArrayList<>();
        LinkedHashSet<String> sortedFields = new LinkedHashSet<>();
        for (CacheOrder order : annotation.orderBy()) {
            FieldModel field = entity.fields().get(order.field());
            if (field == null) {
                error(method, "@CacheOrder field does not exist or is not persisted: " + order.field());
                return null;
            }
            if (!sortedFields.add(field.javaName())) {
                error(method, "@CacheOrder field is duplicated: " + field.javaName());
                return null;
            }
            sorts.add(new SortModel(field, order.direction()));
            if (field.encryption() != null) { error(method, "F-3 encryption: encrypted order fields are forbidden"); return null; }
        }
        if (!sortedFields.contains(entity.idField().javaName())) {
            CacheOrder.Direction tieBreakerDirection = sorts.isEmpty()
                    ? CacheOrder.Direction.ASC
                    : sorts.get(sorts.size() - 1).direction();
            sorts.add(new SortModel(entity.idField(), tieBreakerDirection));
        }

        String limitParameter = annotation.limitParameter().trim();
        String windowParameter = annotation.windowParameter().trim();
        if (!limitParameter.isEmpty() && !windowParameter.isEmpty()) {
            error(method, "@CacheRouteQuery cannot declare both limitParameter and windowParameter");
            return null;
        }
        if (limitParameter.isEmpty() && windowParameter.isEmpty()) {
            List<ParameterModel> windows = parameters.values().stream()
                    .filter(parameter -> processingEnv.getTypeUtils().erasure(parameter.type()).toString()
                            .equals(WINDOW_REQUEST))
                    .toList();
            if (windows.size() > 1) {
                error(method, "Multiple WindowRequest parameters require an explicit windowParameter");
                return null;
            }
            if (windows.size() == 1) {
                windowParameter = windows.get(0).name();
            } else {
                LinkedHashSet<String> predicateParameters = new LinkedHashSet<>();
                groups.values().forEach(group -> group.stream()
                        .map(PredicateModel::parameter)
                        .filter(value -> !value.isEmpty())
                        .forEach(predicateParameters::add));
                List<ParameterModel> limits = parameters.values().stream()
                        .filter(parameter -> !predicateParameters.contains(parameter.name()))
                        .filter(parameter -> parameter.typeName().equals("int")
                                || parameter.typeName().equals("java.lang.Integer"))
                        .toList();
                if (limits.size() > 1) {
                    error(method, "Multiple unused int parameters require an explicit limitParameter");
                    return null;
                }
                if (limits.size() == 1) {
                    limitParameter = limits.get(0).name();
                }
            }
        }
        if (!limitParameter.isEmpty()) {
            ParameterModel parameter = parameters.get(limitParameter);
            if (parameter == null || !(parameter.typeName().equals("int") || parameter.typeName().equals("java.lang.Integer"))) {
                error(method, "limitParameter must name an int parameter");
                return null;
            }
        }
        if (!windowParameter.isEmpty()) {
            ParameterModel parameter = parameters.get(windowParameter);
            if (parameter == null || !processingEnv.getTypeUtils().erasure(parameter.type()).toString().equals(WINDOW_REQUEST)) {
                error(method, "windowParameter must name a WindowRequest parameter");
                return null;
            }
        }
        if (limitParameter.isEmpty() && windowParameter.isEmpty() && annotation.fixedLimit() <= 0) {
            error(method, "fixedLimit must be greater than zero");
            return null;
        }
        LinkedHashSet<String> consumedParameters = new LinkedHashSet<>();
        groups.values().forEach(group -> group.stream()
                .map(PredicateModel::parameter)
                .filter(value -> !value.isEmpty())
                .forEach(consumedParameters::add));
        if (!limitParameter.isEmpty()) consumedParameters.add(limitParameter);
        if (!windowParameter.isEmpty()) consumedParameters.add(windowParameter);
        if (!redisScoreParameter.isEmpty()) consumedParameters.add(redisScoreParameter);
        if (!redisIdParameter.isEmpty()) consumedParameters.add(redisIdParameter);
        if (!consumedParameters.equals(parameters.keySet())) {
            LinkedHashSet<String> unused = new LinkedHashSet<>(parameters.keySet());
            unused.removeAll(consumedParameters);
            error(method, "Every route method parameter must be consumed by @CacheRouteQuery; unused=" + unused);
            return null;
        }
        return new QueryModel(
                groups.entrySet().stream()
                        .sorted(Map.Entry.comparingByKey())
                        .map(entry -> List.copyOf(entry.getValue()))
                        .toList(),
                List.copyOf(sorts),
                limitParameter,
                windowParameter,
                Math.max(1, annotation.fixedLimit()),
                redisIndex, redisScoreParameter, redisIdParameter
        );
    }

    private boolean isPredicateParameterCompatible(
            FieldModel field,
            CachePredicate.Operator operator,
            ParameterModel parameter
    ) {
        if (operator == CachePredicate.Operator.CONTAINS || operator == CachePredicate.Operator.STARTS_WITH) {
            return boxedTypeName(field.type()).equals(String.class.getCanonicalName())
                    && boxedTypeName(parameter.type()).equals(String.class.getCanonicalName());
        }
        if (operator != CachePredicate.Operator.IN) {
            return processingEnv.getTypeUtils().isSameType(boxed(field.type()), boxed(parameter.type()));
        }
        TypeElement collection = processingEnv.getElementUtils().getTypeElement("java.util.Collection");
        if (!(parameter.type() instanceof DeclaredType declared)
                || collection == null
                || !processingEnv.getTypeUtils().isAssignable(
                        processingEnv.getTypeUtils().erasure(parameter.type()),
                        processingEnv.getTypeUtils().erasure(collection.asType()))
                || declared.getTypeArguments().size() != 1) {
            return false;
        }
        return processingEnv.getTypeUtils().isSameType(
                boxed(field.type()),
                boxed(declared.getTypeArguments().get(0))
        );
    }

    private boolean areConstantsCompatible(FieldModel field, CachePredicate.ConstantType constantType) {
        String expected = switch (constantType) {
            case STRING -> String.class.getCanonicalName();
            case INTEGER -> Integer.class.getCanonicalName();
            case LONG -> Long.class.getCanonicalName();
            case DOUBLE -> Double.class.getCanonicalName();
            case DECIMAL -> "java.math.BigDecimal";
            case BOOLEAN -> Boolean.class.getCanonicalName();
        };
        return boxedTypeName(field.type()).equals(expected);
    }

    private boolean areConstantValuesValid(List<String> constants, CachePredicate.ConstantType type) {
        try {
            for (String constant : constants) {
                switch (type) {
                    case STRING -> {
                        if (constant == null) return false;
                    }
                    case INTEGER -> Integer.parseInt(constant);
                    case LONG -> Long.parseLong(constant);
                    case DOUBLE -> Double.parseDouble(constant);
                    case DECIMAL -> new java.math.BigDecimal(constant);
                    case BOOLEAN -> {
                        if (!"true".equalsIgnoreCase(constant) && !"false".equalsIgnoreCase(constant)) {
                            return false;
                        }
                    }
                }
            }
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private TypeMirror boxed(TypeMirror type) {
        if (type.getKind().isPrimitive()) {
            return processingEnv.getTypeUtils().boxedClass((PrimitiveType) type).asType();
        }
        return type;
    }

    private String boxedTypeName(TypeMirror type) {
        return boxed(type).toString();
    }

    private boolean isSafeRouteName(String value) {
        return value != null && value.trim().matches("[A-Za-z0-9][A-Za-z0-9._:-]*");
    }

    private ProjectionModel resolveProjection(ExecutableElement method, TypeMirror projectionType, EntityModel entity) {
        Element projectionElement = processingEnv.getTypeUtils().asElement(projectionType);
        if (!(projectionElement instanceof TypeElement projection)) {
            error(method, "Projection must be a concrete @CacheProjectionRecord type");
            return null;
        }
        CacheProjectionRecord annotation = projection.getAnnotation(CacheProjectionRecord.class);
        if (annotation == null) {
            error(method, "Projection route type must declare @CacheProjectionRecord");
            return null;
        }
        TypeMirror source = mirroredSource(annotation);
        if (!processingEnv.getTypeUtils().isSameType(source, entity.type().asType())) {
            error(method, "Projection source does not match repository entity: " + projection.getQualifiedName());
            return null;
        }
        String packageName = processingEnv.getElementUtils().getPackageOf(projection).getQualifiedName().toString();
        String simpleName = projection.getSimpleName().toString();
        return new ProjectionModel(
                projection.getQualifiedName().toString(),
                packageName + "." + simpleName + "Projection",
                decapitalize(simpleName) + "Projection",
                decapitalize(simpleName) + "Repository"
        );
    }

    private WarmMethod resolveWarmMethod(
            ExecutableElement method,
            WarmRoute annotation,
            RepositoryDefaultsModel defaults
    ) {
        int maxRows = explicitOrDefault(
                method, WarmRoute.class, "maxRows", annotation.maxRows(), defaults.warmMaxRows());
        if (!processingEnv.getTypeUtils().erasure(method.getReturnType()).toString().equals(WARM_PLAN)) {
            error(method, "@WarmRoute method must return CacheWarmPlan");
            return null;
        }
        if (!isSafeRouteName(annotation.value()) || annotation.from().isBlank()
                || maxRows <= 0 || maxRows > 1_000) {
            error(method, "@WarmRoute requires a safe non-blank value/from and maxRows between 1 and 1000");
            return null;
        }
        if (annotation.coverageTtlSeconds() < 60L) {
            error(method, "@WarmRoute.coverageTtlSeconds must be at least 60");
            return null;
        }
        LinkedHashMap<String, ParameterModel> parameters = parameters(method);
        String scope = annotation.coverageScopeParameter().trim();
        if (!scope.isEmpty() && !parameters.containsKey(scope)) {
            error(method, "@WarmRoute coverageScopeParameter was not found: " + scope);
            return null;
        }
        String maxRowsParameter = annotation.maxRowsParameter().trim();
        ParameterModel resolvedMaxRowsParameter = null;
        if (!maxRowsParameter.isBlank()) {
            resolvedMaxRowsParameter = parameters.get(maxRowsParameter);
            if (resolvedMaxRowsParameter == null || !(resolvedMaxRowsParameter.typeName().equals("int")
                    || resolvedMaxRowsParameter.typeName().equals("java.lang.Integer"))) {
                error(method, "@WarmRoute maxRowsParameter must name an int parameter");
                return null;
            }
        }
        String targetParameter = annotation.targetParameter().trim();
        ParameterModel resolvedTargetParameter = null;
        if (!targetParameter.isBlank()) {
            if (annotation.projectionsOnly()) {
                error(method, "@WarmRoute cannot combine projectionsOnly=true with targetParameter");
                return null;
            }
            resolvedTargetParameter = parameters.get(targetParameter);
            if (resolvedTargetParameter == null || !resolvedTargetParameter.typeName().equals(WARM_TARGET)) {
                error(method, "@WarmRoute targetParameter must name a CacheWarmTarget parameter");
                return null;
            }
        }
        return new WarmMethod(
                method,
                method.getSimpleName().toString(),
                method.getReturnType().toString(),
                annotation.value().trim(),
                annotation.from().trim(),
                List.copyOf(parameters.values()),
                maxRows,
                resolvedMaxRowsParameter,
                resolvedTargetParameter,
                scope,
                Math.max(60L, annotation.coverageTtlSeconds()),
                annotation.projectionsOnly()
        );
    }

    private WarmMethod resolveWarmParameters(WarmMethod warm, RouteMethod source) {
        Set<String> required = new LinkedHashSet<>();
        for (List<PredicateModel> group : source.query().groups()) {
            for (PredicateModel predicate : group) {
                if (!predicate.parameter().isEmpty()) required.add(predicate.parameter());
            }
        }
        Map<String, ParameterModel> available = new HashMap<>();
        warm.parameters().forEach(parameter -> available.put(parameter.name(), parameter));
        for (String parameter : required) {
            ParameterModel sourceParameter = source.parameters().stream()
                    .filter(candidate -> candidate.name().equals(parameter))
                    .findFirst().orElse(null);
            ParameterModel warmParameter = available.get(parameter);
            if (sourceParameter == null || warmParameter == null
                    || !processingEnv.getTypeUtils().isSameType(sourceParameter.type(), warmParameter.type())) {
                error(warm.element(), "@WarmRoute must declare query parameter with matching type: " + parameter);
                return null;
            }
        }
        String coverageScope = warm.coverageScopeParameter().isBlank()
                ? source.coverageScopeParameter()
                : warm.coverageScopeParameter();
        if (!coverageScope.isBlank() && !required.contains(coverageScope)) {
            error(warm.element(), "@WarmRoute coverage scope must also be a source route query parameter");
            return null;
        }

        ParameterModel targetParameter = warm.targetParameter();
        if (targetParameter == null) {
            List<ParameterModel> candidates = available.values().stream()
                    .filter(parameter -> !required.contains(parameter.name()))
                    .filter(parameter -> parameter.typeName().equals(WARM_TARGET))
                    .toList();
            if (candidates.size() > 1) {
                error(warm.element(), "Multiple CacheWarmTarget parameters require an explicit targetParameter");
                return null;
            }
            if (candidates.size() == 1) {
                if (warm.projectionsOnly()) {
                    error(warm.element(), "@WarmRoute cannot combine projectionsOnly=true with a CacheWarmTarget parameter");
                    return null;
                }
                targetParameter = candidates.get(0);
            }
        }

        ParameterModel maxRowsParameter = warm.maxRowsParameter();
        if (maxRowsParameter == null) {
            ParameterModel resolvedTarget = targetParameter;
            List<ParameterModel> candidates = available.values().stream()
                    .filter(parameter -> !required.contains(parameter.name()))
                    .filter(parameter -> resolvedTarget == null || !parameter.name().equals(resolvedTarget.name()))
                    .filter(parameter -> parameter.typeName().equals("int")
                            || parameter.typeName().equals("java.lang.Integer"))
                    .toList();
            if (candidates.size() > 1) {
                error(warm.element(), "Multiple warm row-limit candidates require an explicit maxRowsParameter");
                return null;
            }
            if (candidates.size() == 1) {
                maxRowsParameter = candidates.get(0);
            }
        }
        LinkedHashSet<String> allowed = new LinkedHashSet<>(required);
        if (maxRowsParameter != null) allowed.add(maxRowsParameter.name());
        if (targetParameter != null) allowed.add(targetParameter.name());
        if (!allowed.equals(available.keySet())) {
            LinkedHashSet<String> unused = new LinkedHashSet<>(available.keySet());
            unused.removeAll(allowed);
            error(warm.element(), "Every warm method parameter must be used by the source query or maxRows; unused="
                    + unused);
            return null;
        }
        return new WarmMethod(
                warm.element(),
                warm.name(),
                warm.returnType(),
                warm.routeName(),
                warm.fromMethod(),
                warm.parameters(),
                warm.maxRows(),
                maxRowsParameter,
                targetParameter,
                coverageScope,
                warm.coverageTtlSeconds(),
                warm.projectionsOnly()
        );
    }

    private String renderImplementation(RepositoryModel model) {
        EntityModel entity = model.entity();
        String implementationName = simpleName(model.implementationQualifiedName());
        StringBuilder out = new StringBuilder(16_384);
        out.append("package ").append(model.packageName()).append(";\n\n");
        out.append("public final class ").append(implementationName).append(" implements ")
                .append(model.repositoryName()).append(" {\n");
        out.append("    private static final int MAX_BULK_SIZE = 1000;\n");
        renderRepositoryRouteCatalog(out, model);
        renderRouteConstants(out, model);
        out.append("    private final com.reactor.cachedb.core.api.CacheSession cacheDatabase;\n");
        out.append("    private final com.reactor.cachedb.core.model.EntityCodec<").append(entity.typeName()).append("> runtimeCodec;\n");
        out.append("    private final java.util.function.BiFunction<").append(entity.typeName()).append(", String, Object> columnAccessor;\n");
        out.append("    private final com.reactor.cachedb.core.api.EntityRepository<")
                .append(entity.typeName()).append(", ").append(entity.idField().typeName()).append("> hotRepository;\n");
        out.append("    private final java.util.function.Function<com.reactor.cachedb.core.query.QuerySpec, java.util.List<")
                .append(entity.typeName()).append(">> hotQueryFn;\n");
        out.append("    private final java.util.concurrent.locks.ReentrantLock sourceBindingLock = new java.util.concurrent.locks.ReentrantLock();\n");
        out.append("    private volatile com.reactor.cachedb.core.api.SourceRepository<")
                .append(entity.typeName()).append(", ").append(entity.idField().typeName()).append("> sourceRepository;\n");
        if (!model.sourceSqlMethods().isEmpty()) {
            out.append("    private volatile com.reactor.cachedb.core.repository.SourceSqlRepository<")
                    .append(entity.typeName()).append("> sourceSqlRepository;\n");
        }
        for (ProjectionModel projection : model.projections()) {
            out.append("    private final com.reactor.cachedb.core.projection.EntityProjection<")
                    .append(entity.typeName()).append(", ").append(projection.typeName()).append(", ")
                    .append(entity.idField().typeName()).append("> ").append(projection.fieldName()).append(";\n");
            out.append("    private final com.reactor.cachedb.core.api.ProjectionRepository<")
                    .append(projection.typeName()).append(", ").append(entity.idField().typeName()).append("> ")
                    .append(projection.repositoryFieldName()).append(";\n");
            out.append("    private final java.util.function.BiFunction<").append(projection.typeName()).append(", String, Object> ")
                    .append(projection.fieldName()).append("ColumnAccessor;\n");
            out.append("    private final java.util.function.Function<com.reactor.cachedb.core.query.QuerySpec, java.util.List<")
                    .append(projection.typeName()).append(">> ").append(projection.repositoryFieldName()).append("QueryFn;\n");
        }
        for (int li = 0; li < model.lookupMethods().size(); li++) {
            LookupMethod lookup = model.lookupMethods().get(li);
            if (!lookup.relation().isBlank() && lookup.relationLimit() == null) {
                out.append("    private final com.reactor.cachedb.core.api.EntityRepository<")
                        .append(entity.typeName()).append(", ").append(entity.idField().typeName())
                        .append("> lookupRepo").append(li).append(";\n");
            }
        }
        out.append('\n');
        out.append("    public ").append(implementationName)
                .append("(com.reactor.cachedb.starter.CacheDatabase cacheDatabase) {\n");
        out.append("        this((com.reactor.cachedb.core.api.CacheSession) cacheDatabase);\n    }\n\n");
        out.append("    public ").append(implementationName).append("(com.reactor.cachedb.core.api.CacheSession cacheDatabase) {\n");
        out.append("        this.cacheDatabase = java.util.Objects.requireNonNull(cacheDatabase, \"cacheDatabase\");\n");
        out.append("        com.reactor.cachedb.core.model.EntityCodec<").append(entity.typeName())
                .append("> resolvedCodec = cacheDatabase.runtimeCodec(").append(entity.bindingTypeName())
                .append(".METADATA, ").append(entity.bindingTypeName()).append(".CODEC);\n");
        out.append("        this.runtimeCodec = resolvedCodec != null ? resolvedCodec : ")
                .append(entity.bindingTypeName()).append(".CODEC;\n");
        out.append("        this.columnAccessor = this.runtimeCodec::entityColumnValue;\n");
        out.append("        this.hotRepository = ").append(entity.bindingTypeName()).append(".repository(cacheDatabase);\n");
        out.append("        this.hotQueryFn = this.hotRepository::query;\n");
        for (ProjectionModel projection : model.projections()) {
            out.append("        this.").append(projection.fieldName()).append(" = ")
                    .append(projection.generatedTypeName()).append(".PROJECTION;\n");
            out.append("        cacheDatabase.registerProjection(").append(entity.bindingTypeName()).append(".METADATA, this.")
                    .append(projection.fieldName()).append(");\n");
            out.append("        this.").append(projection.repositoryFieldName()).append(" = hotRepository.projected(this.")
                    .append(projection.fieldName()).append(");\n");
            out.append("        this.").append(projection.fieldName()).append("ColumnAccessor = this.")
                    .append(projection.fieldName()).append("::columnValue;\n");
            out.append("        this.").append(projection.repositoryFieldName()).append("QueryFn = this.")
                    .append(projection.repositoryFieldName()).append("::query;\n");
        }
        for (int li = 0; li < model.lookupMethods().size(); li++) {
            LookupMethod lookup = model.lookupMethods().get(li);
            if (!lookup.relation().isBlank() && lookup.relationLimit() == null) {
                out.append("        this.lookupRepo").append(li)
                        .append(" = this.hotRepository.withRelationLimit(")
                        .append(quote(lookup.relation())).append(", ").append(lookup.fixedRelationLimit()).append(");\n");
            }
        }
        out.append("    }\n\n");

        renderSourceBindings(out, model);
        renderBaseMethods(out, model);
        out.append("    @Override public com.reactor.cachedb.core.async.CacheAsyncExecutor asyncExecutor() { return hotRepository.asyncExecutor(); }\n");
        for (int li = 0; li < model.lookupMethods().size(); li++) {
            renderLookupMethod(out, model.lookupMethods().get(li), li);
        }
        for (RouteMethod route : model.routes()) {
            renderRouteMethod(out, model, route);
            renderQueryBuilder(out, route);
        }
        for (SourceSqlMethod sourceSql : model.sourceSqlMethods()) {
            renderSourceSqlMethod(out, model, sourceSql);
        }
        for (CommandMethod command : model.commandMethods()) {
            renderCommandMethod(out, model, command);
        }
        for (PatchMethod patch : model.patchMethods()) {
            out.append("    @Override public ").append(patch.returnType()).append(' ').append(patch.name())
                    .append('(').append(renderParameters(patch.parameters())).append(") {\n")
                    .append("        java.util.Map<String, Object> changes = new java.util.LinkedHashMap<>(")
                    .append(patch.columns().size() * 4 / 3 + 2).append(");\n");
            patch.columns().forEach((column, parameter) -> {
                out.append("        changes.put(").append(quote(column)).append(", ");
                var delta = patch.deltas().get(column);
                if (delta == null) out.append(parameter.name());
                else out.append("new com.reactor.cachedb.core.model.PatchDeltaSpec(")
                        .append(quote(parameter.name())).append(", ").append(quote(column)).append(", ")
                        .append(parameter.name()).append(", ").append(delta.min()).append("L, ").append(delta.max()).append("L)");
                out.append(");\n");
            });
            String invocation = "hotRepository." + (patch.returnType().equals(model.entity().typeName()) ? "patch(" : "patchWithReceipt(")
                    + patch.id().name() + ", changes)";
            if (patch.returnType().equals("void")) out.append("        ").append(invocation).append(";\n");
            else if (patch.returnType().equals("boolean")) out.append("        return hotRepository.patchIfPresent(")
                    .append(patch.id().name()).append(", changes);\n");
            else out.append("        return ").append(invocation).append(";\n");
            out.append("    }\n");
        }
        for (AggregateMethod aggregate : model.aggregateMethods()) {
            out.append("    @Override public ").append(aggregate.returnType()).append(' ').append(aggregate.name())
                    .append('(').append(renderParameters(aggregate.parameters())).append(") {\n")
                    .append("        var group = ");
            if (aggregate.filters().isEmpty()) {
                out.append("com.reactor.cachedb.core.query.QueryGroup.empty();\n");
            } else {
                out.append("com.reactor.cachedb.core.query.QueryGroup.and(");
                int idx = 0;
                for (var entry : aggregate.filters().entrySet()) {
                    if (idx++ > 0) out.append(", ");
                    out.append("com.reactor.cachedb.core.query.QueryFilter.eq(")
                            .append(quote(entry.getKey())).append(", ").append(entry.getValue().name()).append(')');
                }
                out.append(");\n");
            }
            out.append("        var result = hotRepository.aggregate(new com.reactor.cachedb.core.query.AggregateSpec(")
                    .append("com.reactor.cachedb.core.query.AggregateFunction.").append(aggregate.function()).append(", ")
                    .append(quote(aggregate.field())).append(", group));\n        return result");
            if (!aggregate.returnType().equals("com.reactor.cachedb.core.query.AggregateResult"))
                out.append('.').append(switch (aggregate.function()) { case "COUNT" -> "count"; case "SUM" -> "sum";
                    case "MIN" -> "min"; case "MAX" -> "max"; default -> "average"; }).append("()");
            out.append(";\n    }\n");
        }
        out.append("    @Override public java.util.Map<String, com.reactor.cachedb.core.query.AggregateResult> aggregateBy(String group, com.reactor.cachedb.core.query.AggregateSpec spec) { return hotRepository.aggregateBy(group, spec); }\n");
        for (int facetIndex = 0; facetIndex < model.facetMethods().size(); facetIndex++) {
            FacetMethod facet = model.facetMethods().get(facetIndex);
            out.append("    @Override public ").append(facet.returnType()).append(' ').append(facet.name()).append('(')
                    .append(renderParameters(facet.parameters())).append(") {\n        var group = ");
            if (facet.filters().isEmpty() && facet.constants().isEmpty()) {
                out.append("com.reactor.cachedb.core.query.QueryGroup.empty();\n");
            } else {
                out.append("com.reactor.cachedb.core.query.QueryGroup.and(");
                int idx = 0;
                for (var entry : facet.filters().entrySet()) {
                    if (idx++ > 0) out.append(", ");
                    out.append("com.reactor.cachedb.core.query.QueryFilter.eq(")
                            .append(quote(entry.getKey())).append(", ").append(entry.getValue().name()).append(')');
                }
                for (int cIdx = 0; cIdx < facet.constants().size(); cIdx++) {
                    if (idx++ > 0) out.append(", ");
                    out.append(facetFilterConstant(facetIndex, cIdx));
                }
                out.append(");\n");
            }
            out.append("        var result = hotRepository.aggregateBy(").append(quote(facet.group())).append(", new com.reactor.cachedb.core.query.AggregateSpec(com.reactor.cachedb.core.query.AggregateFunction.")
                    .append(facet.function()).append(", ").append(quote(facet.field())).append(", group));\n");
            if (facet.returnType().contains("AggregateResult")) out.append("        return result;\n");
            else {
                String type = facet.returnType().contains("BigDecimal") ? "java.math.BigDecimal" : "java.lang.Long";
                out.append("        var mapped = new java.util.LinkedHashMap<String, ").append(type).append(">();\n")
                        .append("        result.forEach((key, value) -> { var number = value.numericValue(com.reactor.cachedb.core.query.AggregateFunction.")
                        .append(facet.function()).append("); mapped.put(key, number == null ? null : number")
                        .append(type.equals("java.lang.Long") ? ".longValueExact()" : "").append("); });\n")
                        .append("        return java.util.Collections.unmodifiableMap(mapped);\n");
            }
            out.append("    }\n");
        }
        for (WarmMethod warm : model.warmMethods()) {
            RouteMethod source = model.routes().stream().filter(route -> route.name().equals(warm.fromMethod())).findFirst().orElseThrow();
            renderWarmMethod(out, model, warm, source);
        }
        out.append("}\n");
        return out.toString();
    }

    private void renderLookupMethod(StringBuilder out, LookupMethod lookup, int index) {
        out.append("    @Override\n    public ").append(lookup.returnType()).append(' ')
                .append(lookup.name()).append('(').append(renderParameters(lookup.parameters())).append(") {\n");
        if (lookup.relation().isBlank()) {
            out.append("        return hotRepository.findHotById(").append(lookup.id().name()).append(");\n");
        } else if (lookup.relationLimit() == null) {
            out.append("        return lookupRepo").append(index)
                    .append(".findHotById(").append(lookup.id().name()).append(");\n");
        } else {
            out.append("        int resolvedRelationLimit = ").append(lookup.relationLimit().name()).append(";\n")
                    .append("        if (resolvedRelationLimit <= 0 || resolvedRelationLimit > ")
                    .append(lookup.maxRelationRows()).append(") {\n")
                    .append("            throw new IllegalArgumentException(\"Relation preview ")
                    .append(escapeJava(lookup.relation())).append(" accepts between 1 and ")
                    .append(lookup.maxRelationRows()).append(" rows\");\n        }\n")
                    .append("        return hotRepository.withRelationLimit(")
                    .append(quote(lookup.relation())).append(", resolvedRelationLimit).findHotById(")
                    .append(lookup.id().name()).append(");\n");
        }
        out.append("    }\n\n");
    }

    private void renderCommandMethod(StringBuilder out, RepositoryModel model, CommandMethod command) {
        out.append("    @Override\n    public ").append(command.returnType()).append(' ').append(command.name()).append('(')
                .append(renderParameters(command.parameters())).append(") {\n");
        if (command.operation() == CacheCommand.Operation.SAVE_ALL) {
            out.append("        if (").append(command.primary().name()).append(" != null && ")
                    .append(command.primary().name()).append(".size() > ").append(command.maxBatchSize()).append(") {\n")
                    .append("            throw new IllegalArgumentException(\"Command batch exceeds maxBatchSize=")
                    .append(command.maxBatchSize()).append("\");\n        }\n");
            renderResolvedEntities(out, model, command.primary().name(), "commandEntities", "        ");
            out.append("        java.util.List<com.reactor.cachedb.core.model.WriteReceipt<")
                    .append(model.entity().typeName()).append(", ")
                    .append(model.entity().idField().typeName()).append(">> cachedb$receipts = hotRepository.saveAll(")
                    .append("commandEntities);\n");
            if (command.acknowledgement() == CacheCommand.Acknowledgement.SQL_DURABLE) {
                out.append("        cacheDatabase.awaitDurableOrThrow(cachedb$receipts, java.time.Duration.ofMillis(")
                        .append(command.durabilityTimeoutMillis()).append("L), ")
                        .append(quote("repository command/" + model.packageName() + "."
                                + model.repositoryName() + "#" + command.name()))
                        .append(");\n");
            }
            out.append("        return cachedb$receipts;\n");
        } else {
            String invocation = command.operation() == CacheCommand.Operation.DELETE_BY_ID
                    ? "hotRepository.deleteWithReceipt(" + command.primary().name() + ")"
                    : command.expectedVersion() == null
                            ? "hotRepository.saveWithReceipt(ensureGeneratedId(" + command.primary().name() + "))"
                            : "hotRepository.save(ensureGeneratedId(" + command.primary().name() + "), "
                                    + command.expectedVersion().name() + ")";
            out.append("        ").append(command.returnType()).append(" cachedb$receipt = ").append(invocation).append(";\n");
            if (command.acknowledgement() == CacheCommand.Acknowledgement.SQL_DURABLE) {
                out.append("        java.time.Duration cachedb$timeout = java.time.Duration.ofMillis(")
                        .append(command.durabilityTimeoutMillis()).append("L);\n")
                        .append("        cacheDatabase.awaitDurableOrThrow(cachedb$receipt, cachedb$timeout);\n");
            }
            out.append("        return cachedb$receipt;\n");
        }
        out.append("    }\n\n");
    }

    private void renderSourceBindings(StringBuilder out, RepositoryModel model) {
        var entity = model.entity();
        String sourceType = "com.reactor.cachedb.core.api.SourceRepository<" + entity.typeName()
                + ", " + entity.idField().typeName() + ">";
        renderSourceBinding(out, sourceType, "sourceRepository", "cacheDatabase.sourceRepository("
                + entity.bindingTypeName() + ".METADATA, " + entity.bindingTypeName() + ".CODEC)");
        if (!model.sourceSqlMethods().isEmpty()) {
            renderSourceBinding(out, "com.reactor.cachedb.core.repository.SourceSqlRepository<" + entity.typeName() + ">",
                    "sourceSqlRepository", "cacheDatabase.sourceSqlRepository(" + entity.bindingTypeName() + ".CODEC)");
        }
    }

    private void renderSourceBinding(StringBuilder out, String type, String field, String factory) {
        out.append("    private ").append(type).append(" cachedb$").append(field).append("() {\n")
                .append("        var resolved = ").append(field).append(";\n")
                .append("        if (resolved != null) return resolved;\n")
                .append("        sourceBindingLock.lock();\n")
                .append("        try {\n")
                .append("            resolved = ").append(field).append(";\n")
                .append("            if (resolved == null) {\n")
                .append("                resolved = java.util.Objects.requireNonNull(").append(factory).append(", \"source binding\");\n")
                .append("                ").append(field).append(" = resolved;\n")
                .append("            }\n")
                .append("            return resolved;\n")
                .append("        } finally { sourceBindingLock.unlock(); }\n")
                .append("    }\n\n");
    }

    private void renderSourceSqlMethod(StringBuilder out, RepositoryModel model, SourceSqlMethod method) {
        out.append("    @Override\n    public ").append(method.returnType()).append(' ').append(method.name()).append('(')
                .append(renderParameters(method.parameters())).append(") {\n");
        out.append("        if (").append(model.entity().bindingTypeName()).append(".METADATA.tenantFieldName() != null && ")
                .append("!com.reactor.cachedb.core.tenant.CacheTenantContext.isAdministrative()) ")
                .append("throw new IllegalStateException(\"Raw source SQL cannot bypass an active tenant scope; use the scoped source query API\");\n");
        String bindings = method.bindings().isEmpty()
                ? "java.util.List.of()"
                : "java.util.Arrays.asList(" + method.bindings().stream()
                        .map(ParameterModel::name)
                        .reduce((left, right) -> left + ", " + right).orElse("") + ")";
        out.append("        com.reactor.cachedb.core.repository.SourceSqlQuery cachedb$query = new ")
                .append("com.reactor.cachedb.core.repository.SourceSqlQuery(")
                .append(quote(method.sql())).append(", ").append(bindings).append(", ")
                .append(method.maxRows()).append(", ").append(method.queryTimeoutSeconds()).append(");\n")
                .append("        java.util.List<").append(model.entity().typeName())
                .append("> cachedb$sourceRows = cachedb$sourceSqlRepository().query(cachedb$query);\n");
        if (method.projection() == null) {
            out.append("        return new com.reactor.cachedb.core.repository.SourceWindow<>(cachedb$sourceRows, null);\n");
        } else {
            renderSourceProjectionMapping(out, model, method.projection(), "cachedb$sourceRows");
            out.append("        return new com.reactor.cachedb.core.repository.SourceWindow<>(cachedb$rows, null);\n");
        }
        out.append("    }\n\n");
    }

    private void renderBaseMethods(StringBuilder out, RepositoryModel model) {
        EntityModel entity = model.entity();
        String entityType = entity.typeName();
        String idType = entity.idField().typeName();
        out.append("    @Override\n    public com.reactor.cachedb.core.repository.HotLookup<").append(entityType)
                .append("> findHotById(").append(idType).append(" id) {\n")
                .append("        return hotRepository.findHotById(id);\n    }\n\n");
        out.append("    @Override\n    public java.util.Optional<com.reactor.cachedb.core.page.VersionedEntity<")
                .append(entityType).append(">> findVersionedHotById(").append(idType).append(" id) {\n")
                .append("        return hotRepository.findVersionedById(id);\n    }\n\n");
        out.append("    @Override\n    public java.util.Optional<com.reactor.cachedb.core.model.WriteDependency> dependency(")
                .append(idType).append(" id) {\n")
                .append("        return hotRepository.findVersionedById(id).map(versioned -> new ")
                .append("com.reactor.cachedb.core.model.WriteDependency(")
                .append(entity.bindingTypeName()).append(".METADATA.redisNamespace(), java.lang.String.valueOf(id), ")
                .append("versioned.version()));\n    }\n\n");
        out.append("    @Override\n    public java.util.Optional<").append(entityType).append("> findSourceById(")
                .append(idType).append(" id) {\n        return cachedb$sourceRepository().findById(id);\n    }\n\n");
        out.append("    @Override\n    public com.reactor.cachedb.core.model.WriteReceipt<").append(entityType).append(", ")
                .append(idType).append("> save(").append(entityType).append(" entity) {\n")
                .append("        return hotRepository.saveWithReceipt(ensureGeneratedId(entity));\n    }\n\n");
        out.append("    @Override\n    public com.reactor.cachedb.core.model.WriteReceipt<").append(entityType).append(", ")
                .append(idType).append("> save(").append(entityType).append(" entity, long expectedVersion) {\n")
                .append("        return hotRepository.save(ensureGeneratedId(entity), expectedVersion);\n    }\n\n");
        out.append("    @Override\n    public com.reactor.cachedb.core.model.WriteReceipt<").append(entityType).append(", ")
                .append(idType).append("> saveAfter(").append(entityType)
                .append(" entity, com.reactor.cachedb.core.model.WriteDependency dependency) {\n")
                .append("        return hotRepository.saveAfter(ensureGeneratedId(entity), dependency);\n    }\n\n");
        out.append("    @Override\n    public java.util.List<com.reactor.cachedb.core.model.WriteReceipt<")
                .append(entityType).append(", ").append(idType).append(">> saveAll(java.util.Collection<")
                .append(entityType).append("> entities) {\n")
                .append("        if (entities != null && entities.size() > MAX_BULK_SIZE) {\n")
                .append("            throw new IllegalArgumentException(\"Repository bulk command exceeds MAX_BULK_SIZE=\" + MAX_BULK_SIZE);\n")
                .append("        }\n");
        renderResolvedEntities(out, model, "entities", "resolved", "        ");
        out.append("        return hotRepository.saveAll(resolved);\n    }\n\n");
        out.append("    @Override\n    public com.reactor.cachedb.core.model.WriteReceipt<").append(entityType).append(", ")
                .append(idType).append("> deleteById(").append(idType).append(" id) {\n")
                .append("        return hotRepository.deleteWithReceipt(id);\n    }\n\n");
        out.append("    @Override\n    public boolean isDurable(com.reactor.cachedb.core.model.WriteReceipt<?, ?> receipt) {\n")
                .append("        return cacheDatabase.isDurable(receipt);\n    }\n\n");
        out.append("    @Override\n    public boolean awaitDurable(com.reactor.cachedb.core.model.WriteReceipt<?, ?> receipt, java.time.Duration timeout) {\n")
                .append("        return cacheDatabase.awaitDurable(receipt, timeout);\n    }\n\n");
        renderGeneratedIdHelper(out, model);
        out.append("    @Override public com.reactor.cachedb.core.model.WriteReceipt<").append(entityType).append(", ")
                .append(idType).append("> patch(").append(idType).append(" id, java.util.Map<String, Object> changes) {\n")
                .append("        return hotRepository.patchWithReceipt(id, changes);\n    }\n");
    }

    private void renderGeneratedIdHelper(StringBuilder out, RepositoryModel model) {
        EntityModel entity = model.entity();
        GeneratedIdModel generated = entity.idField().generatedId();
        out.append("    private ").append(entity.typeName()).append(" ensureGeneratedId(")
                .append(entity.typeName()).append(" entity) {\n")
                .append("        java.util.Objects.requireNonNull(entity, \"entity\");\n");
        if (generated == null) {
            out.append("        return entity;\n");
        } else {
            out.append("        if (").append(entity.bindingTypeName())
                    .append(".METADATA.idAccessor().apply(entity) != null) {\n")
                    .append("            return entity;\n        }\n")
                    .append("        ").append(entity.idField().typeName()).append(" generatedId = ")
                    .append(generatedIdExpression(entity, generated)).append(";\n")
                    .append("        return ").append(entity.bindingTypeName()).append(".withId(entity, generatedId);\n");
        }
        out.append("    }\n\n");
    }

    private String generatedIdExpression(EntityModel entity, GeneratedIdModel generated) {
        return switch (generated.strategy()) {
            case UUID -> "cacheDatabase.idGenerator().nextUuid()";
            case ULID -> "cacheDatabase.idGenerator().nextUlid()";
            case SEQUENCE -> "java.lang.Long.valueOf(cacheDatabase.idGenerator().nextSequence("
                    + quote(generated.sequence().isBlank()
                    ? entity.type().getSimpleName().toString().toLowerCase(java.util.Locale.ROOT)
                    : generated.sequence())
                    + ", " + generated.allocationSize() + "))";
        };
    }

    private void renderRouteMethod(StringBuilder out, RepositoryModel model, RouteMethod route) {
        out.append("    @Override\n    public ").append(route.returnType()).append(' ').append(route.name()).append('(')
                .append(renderParameters(route.parameters())).append(") {\n");
        String window = windowExpression(route);
        out.append("        com.reactor.cachedb.core.repository.WindowRequest cachedb$window = ").append(window).append(";\n");
        int routeLimit = route.kind() == RouteKind.HOT ? route.pageSize() : route.maxRows();
        out.append("        if (cachedb$window.limit() > ").append(routeLimit).append(") {\n")
                .append("            throw new IllegalArgumentException(\"Route ")
                .append(escapeJava(route.routeName())).append(" accepts at most ").append(routeLimit)
                .append(" rows per request\");\n        }\n");
        out.append("        com.reactor.cachedb.core.query.QuerySpec cachedb$query = build")
                .append(capitalize(route.name())).append("Query(")
                .append(renderQueryArguments(route, "cachedb$window")).append(");\n");
        String rawType = route.projection() == null ? model.entity().typeName() : route.projection().typeName();
        String repository = route.kind() == RouteKind.HOT && route.projection() != null
                ? route.projection().repositoryFieldName()
                : (route.kind() == RouteKind.HOT ? "hotRepository" : "cachedb$sourceRepository()");
        if (!route.query().redisCompositeIndex().isEmpty()) {
            boolean longScore = com.reactor.cachedb.core.query.RedisLexicalScoreContract.long53Type(
                    route.query().sorts().get(0).field().typeName());
            String afterScore = route.query().redisScoreParameter().isEmpty() ? "null" : route.query().redisScoreParameter();
            String afterId = route.query().redisIdParameter().isEmpty() ? "null" : route.query().redisIdParameter();
            out.append("        com.reactor.cachedb.core.repository.CursorPage<").append(rawType).append("> cachedb$page = ")
                    .append("com.reactor.cachedb.core.route.RouteCacheContext.supplyWithContract(")
                    .append(contractConstant(route)).append(", () -> com.reactor.cachedb.core.api.RedisLexicalWindowRepository.")
                    .append(longScore ? "readLong(" : "read(")
                    .append(repository).append(", cachedb$query, cachedb$window, ")
                    .append(quote(route.query().redisCompositeIndex())).append(", ").append(quote(route.routeName())).append(", ")
                    .append(scopeExpression(route.coverageScopeParameter())).append(", ").append(afterScore).append(", ")
                    .append(afterId).append("));\n");
            out.append("        com.reactor.cachedb.core.route.RouteCoverage cachedb$coverage = cacheDatabase.routeCoverage(")
                    .append(quote(route.routeName())).append(", ").append(scopeExpression(route.coverageScopeParameter()))
                    .append(", ").append(stalenessConstant(route)).append(");\n");
            out.append("        return new com.reactor.cachedb.core.repository.HotWindow<>(cachedb$page.items(), ")
                    .append("cachedb$page.nextCursor(), cachedb$coverage)")
                    .append(route.pageReturn() ? ".completePage()" : "").append(";\n    }\n\n");
            return;
        }
        if (route.kind() == RouteKind.HOT) {
            String queryFnField = route.projection() != null
                    ? route.projection().repositoryFieldName() + "QueryFn"
                    : "hotQueryFn";
            out.append("        java.util.List<").append(rawType).append("> cachedb$rows = ")
                    .append("com.reactor.cachedb.core.route.RouteCacheContext.supplyWithContract(")
                    .append(contractConstant(route)).append(", ").append(queryFnField).append(", cachedb$query);\n");
            out.append("        com.reactor.cachedb.core.route.RouteCoverage cachedb$coverage = cacheDatabase.routeCoverage(")
                    .append(quote(route.routeName())).append(", ").append(scopeExpression(route.coverageScopeParameter()))
                    .append(", ").append(stalenessConstant(route)).append(");\n");
            if (route.coverageScopeParameter().isBlank()) {
                out.append("        return com.reactor.cachedb.core.query.KeysetPagination.hotWindowWithFingerprint(cachedb$rows, cachedb$window, sorts")
                        .append(capitalize(route.name())).append("(), ").append(extractor(model, route))
                        .append(", cachedb$coverage, ").append(cursorFpConstant(route)).append(")")
                        .append(route.pageReturn() ? ".completePage()" : "")
                        .append(";\n");
            } else {
                out.append("        return com.reactor.cachedb.core.query.KeysetPagination.hotWindow(cachedb$rows, cachedb$window, sorts")
                        .append(capitalize(route.name())).append("(), ").append(extractor(model, route))
                        .append(", cachedb$coverage, ").append(quote(route.routeName())).append(", ")
                        .append(scopeExpression(route.coverageScopeParameter())).append(")")
                        .append(route.pageReturn() ? ".completePage()" : "")
                        .append(";\n");
            }
        } else {
            if (route.projection() == null) {
                out.append("        java.util.List<").append(rawType)
                        .append("> cachedb$rows = cachedb$sourceRepository().query(cachedb$query);\n");
            } else {
                out.append("        java.util.List<").append(model.entity().typeName())
                        .append("> cachedb$sourceRows = cachedb$sourceRepository().query(cachedb$query);\n");
                renderSourceProjectionMapping(out, model, route.projection(), "cachedb$sourceRows");
            }
            if (route.coverageScopeParameter().isBlank()) {
                out.append("        return com.reactor.cachedb.core.query.KeysetPagination.sourceWindowWithFingerprint(cachedb$rows, cachedb$window, sorts")
                        .append(capitalize(route.name())).append("(), ").append(extractor(model, route)).append(", ")
                        .append(cursorFpConstant(route)).append(")")
                        .append(route.pageReturn() ? ".page()" : "")
                        .append(";\n");
            } else {
                out.append("        return com.reactor.cachedb.core.query.KeysetPagination.sourceWindow(cachedb$rows, cachedb$window, sorts")
                        .append(capitalize(route.name())).append("(), ").append(extractor(model, route)).append(", ")
                        .append(quote(route.routeName())).append(", ")
                        .append(scopeExpression(route.coverageScopeParameter())).append(")")
                        .append(route.pageReturn() ? ".page()" : "")
                        .append(";\n");
            }
        }
        out.append("    }\n\n");
    }

    private void renderSourceProjectionMapping(
            StringBuilder out,
            RepositoryModel model,
            ProjectionModel projection,
            String sourceRows
    ) {
        out.append("        java.util.ArrayList<").append(projection.typeName())
                .append("> cachedb$rows = new java.util.ArrayList<>(").append(sourceRows).append(".size());\n")
                .append("        java.util.function.Function<").append(model.entity().typeName()).append(", ")
                .append(projection.typeName()).append("> cachedb$projector = ")
                .append(projection.fieldName()).append(".projector();\n")
                .append("        for (").append(model.entity().typeName()).append(" cachedb$sourceRow : ")
                .append(sourceRows).append(") {\n")
                .append("            ").append(projection.typeName())
                .append(" cachedb$projected = cachedb$projector.apply(cachedb$sourceRow);\n")
                .append("            if (cachedb$projected != null) {\n")
                .append("                cachedb$rows.add(cachedb$projected);\n")
                .append("            }\n")
                .append("        }\n");
    }

    private void renderQueryBuilder(StringBuilder out, RouteMethod route) {
        String suffix = capitalize(route.name());
        out.append("    private com.reactor.cachedb.core.query.QuerySpec build").append(suffix).append("Query(")
                .append(renderBuilderParameters(route)).append(") {\n");
        if (!route.query().redisCompositeIndex().isEmpty()) {
            out.append("        return ").append(renderDirectBaseQuery(route, sortsConstant(route), "window.limit()")).append(";\n    }\n\n");
        } else {
            boolean allConst = isAllConstantQuery(route.query());
            if (!allConst) {
                out.append("        if (window == null || window.after() == null) {\n")
                        .append("            int cachedb$ql = window == null ? 101 : window.queryLimit();\n")
                        .append("            return ").append(renderDirectBaseQuery(route, sortsConstant(route), "cachedb$ql")).append(";\n")
                        .append("        }\n");
            }
            String baseExpr = allConst
                    ? baseQueryConstant(route)
                    : renderDirectBaseQuery(route, "java.util.List.of()", "100");
            out.append("        com.reactor.cachedb.core.query.QuerySpec base = ").append(baseExpr).append(";\n");
            if (route.coverageScopeParameter().isBlank()) {
                out.append("        return com.reactor.cachedb.core.query.KeysetPagination.applyWithFingerprint(base, window, sorts")
                        .append(suffix).append("(), ").append(cursorFpConstant(route)).append(");\n    }\n\n");
            } else {
                out.append("        return com.reactor.cachedb.core.query.KeysetPagination.apply(base, window, sorts")
                        .append(suffix).append("(), ").append(quote(route.routeName())).append(", ")
                        .append(scopeExpression(route.coverageScopeParameter())).append(");\n    }\n\n");
            }
        }
        out.append("    private java.util.List<com.reactor.cachedb.core.query.QuerySort> sorts").append(suffix).append("() {\n")
                .append("        return ").append(sortsConstant(route)).append(";\n    }\n\n");
    }

    private void renderRouteConstants(StringBuilder out, RepositoryModel model) {
        for (RouteMethod route : model.routes()) {
            out.append("    private static final java.util.List<com.reactor.cachedb.core.query.QuerySort> ")
                    .append(sortsConstant(route)).append(" = java.util.List.of(");
            appendSortDefinitions(out, route);
            out.append(");\n");
            if (route.coverageScopeParameter().isBlank() && route.query().redisCompositeIndex().isEmpty()) {
                out.append("    private static final String ").append(cursorFpConstant(route))
                        .append(" = com.reactor.cachedb.core.query.KeysetPagination.cursorContractFingerprint(")
                        .append(quote(route.routeName())).append(", \"global\", ")
                        .append(sortsConstant(route)).append(");\n");
            }
            for (int gIdx = 0; gIdx < route.query().groups().size(); gIdx++) {
                List<PredicateModel> group = route.query().groups().get(gIdx);
                for (int pIdx = 0; pIdx < group.size(); pIdx++) {
                    PredicateModel predicate = group.get(pIdx);
                    if (predicate.parameter().isEmpty()) {
                        out.append("    private static final com.reactor.cachedb.core.query.QueryFilter ")
                                .append(routeFilterConstant(route, gIdx, pIdx)).append(" = ")
                                .append(renderPredicate(predicate)).append(";\n");
                    }
                }
            }
            if (route.query().redisCompositeIndex().isEmpty() && isAllConstantQuery(route.query())) {
                out.append("    private static final com.reactor.cachedb.core.query.QuerySpec ")
                        .append(baseQueryConstant(route)).append(" = ")
                        .append(renderDirectBaseQuery(route, "java.util.List.of()", "100")).append(";\n");
            }
            if (route.kind() == RouteKind.HOT) {
                out.append("    private static final com.reactor.cachedb.core.route.RouteCacheContract ")
                        .append(contractConstant(route)).append(" = ")
                        .append(renderContract(model, route)).append(";\n");
                out.append("    private static final java.time.Duration ")
                        .append(stalenessConstant(route)).append(" = java.time.Duration.ofSeconds(")
                        .append(route.maxStalenessSeconds()).append("L);\n");
            }
            if (route.query().windowParameter().isEmpty() && route.query().limitParameter().isEmpty()) {
                out.append("    private static final com.reactor.cachedb.core.repository.WindowRequest ")
                        .append(windowConstant(route)).append(" = com.reactor.cachedb.core.repository.WindowRequest.first(")
                        .append(route.query().fixedLimit()).append(");\n");
            }
        }
        for (int fIdx = 0; fIdx < model.facetMethods().size(); fIdx++) {
            FacetMethod facet = model.facetMethods().get(fIdx);
            for (int cIdx = 0; cIdx < facet.constants().size(); cIdx++) {
                out.append("    private static final com.reactor.cachedb.core.query.QueryFilter ")
                        .append(facetFilterConstant(fIdx, cIdx)).append(" = ")
                        .append(facet.constants().get(cIdx)).append(";\n");
            }
        }
        if (!model.routes().isEmpty() || !model.facetMethods().isEmpty()) {
            out.append('\n');
        }
    }

    private String cursorFpConstant(RouteMethod route) {
        return "ROUTE_CURSOR_FP_" + route.name().replaceAll("[^A-Za-z0-9]", "_")
                .toUpperCase(java.util.Locale.ROOT);
    }

    private String baseQueryConstant(RouteMethod route) {
        return "ROUTE_BASE_" + route.name().replaceAll("[^A-Za-z0-9]", "_")
                .toUpperCase(java.util.Locale.ROOT);
    }

    private String routeFilterConstant(RouteMethod route, int groupIdx, int predIdx) {
        return "ROUTE_FILTER_" + route.name().replaceAll("[^A-Za-z0-9]", "_")
                .toUpperCase(java.util.Locale.ROOT) + "_" + groupIdx + "_" + predIdx;
    }

    private String facetFilterConstant(int facetIdx, int constIdx) {
        return "FACET_FILTER_" + facetIdx + "_" + constIdx;
    }

    private boolean isAllConstantQuery(QueryModel query) {
        for (List<PredicateModel> group : query.groups()) {
            for (PredicateModel predicate : group) {
                if (!predicate.parameter().isEmpty()) {
                    return false;
                }
            }
        }
        return true;
    }

    private String renderDirectBaseQuery(RouteMethod route, String sortsExpr, String limitExpr) {
        QueryModel query = route.query();
        int timeout = route.queryTimeoutSeconds();
        if (query.groups().isEmpty()) {
            if ("java.util.List.of()".equals(sortsExpr) && "100".equals(limitExpr) && timeout == 0) {
                return "com.reactor.cachedb.core.query.QuerySpec.empty()";
            }
            return "com.reactor.cachedb.core.query.QuerySpec.ofAndNodes(java.util.List.of(), "
                    + sortsExpr + ", " + limitExpr + ", " + timeout + ")";
        }
        if (query.groups().size() == 1) {
            List<PredicateModel> predicates = query.groups().get(0);
            StringBuilder list = new StringBuilder("java.util.List.of(");
            for (int pIdx = 0; pIdx < predicates.size(); pIdx++) {
                if (pIdx > 0) list.append(", ");
                PredicateModel predicate = predicates.get(pIdx);
                list.append(predicate.parameter().isEmpty()
                        ? routeFilterConstant(route, 0, pIdx)
                        : renderPredicate(predicate));
            }
            list.append(')');
            return "com.reactor.cachedb.core.query.QuerySpec.ofAndNodes(" + list + ", "
                    + sortsExpr + ", " + limitExpr + ", " + timeout + ")";
        }
        ArrayList<String> groups = new ArrayList<>();
        for (int gIdx = 0; gIdx < query.groups().size(); gIdx++) {
            List<PredicateModel> predicates = query.groups().get(gIdx);
            StringBuilder andArgs = new StringBuilder();
            for (int pIdx = 0; pIdx < predicates.size(); pIdx++) {
                if (pIdx > 0) andArgs.append(", ");
                PredicateModel predicate = predicates.get(pIdx);
                andArgs.append(predicate.parameter().isEmpty()
                        ? routeFilterConstant(route, gIdx, pIdx)
                        : renderPredicate(predicate));
            }
            groups.add("com.reactor.cachedb.core.query.QueryGroup.and(" + andArgs + ")");
        }
        String root = "com.reactor.cachedb.core.query.QueryGroup.or(" + String.join(", ", groups) + ")";
        return "com.reactor.cachedb.core.query.QuerySpec.ofRootNode(" + root + ", "
                + sortsExpr + ", " + limitExpr + ", " + timeout + ")";
    }

    private String stalenessConstant(RouteMethod route) {
        return "ROUTE_STALENESS_" + route.name().replaceAll("[^A-Za-z0-9]", "_")
                .toUpperCase(java.util.Locale.ROOT);
    }

    private String windowConstant(RouteMethod route) {
        return "ROUTE_WINDOW_" + route.name().replaceAll("[^A-Za-z0-9]", "_")
                .toUpperCase(java.util.Locale.ROOT);
    }

    private void appendSortDefinitions(StringBuilder out, RouteMethod route) {
        for (int index = 0; index < route.query().sorts().size(); index++) {
            if (index > 0) out.append(", ");
            SortModel sort = route.query().sorts().get(index);
            out.append("com.reactor.cachedb.core.query.QuerySort.")
                    .append(sort.direction() == CacheOrder.Direction.DESC ? "desc" : "asc")
                    .append('(').append(quote(sort.field().columnName())).append(')');
        }
    }

    private String sortsConstant(RouteMethod route) {
        return "ROUTE_SORTS_" + route.name().replaceAll("[^A-Za-z0-9]", "_")
                .toUpperCase(java.util.Locale.ROOT);
    }

    private String contractConstant(RouteMethod route) {
        return "ROUTE_CONTRACT_" + route.name().replaceAll("[^A-Za-z0-9]", "_")
                .toUpperCase(java.util.Locale.ROOT);
    }

    private void renderResolvedEntities(
            StringBuilder out,
            RepositoryModel model,
            String source,
            String target,
            String indent
    ) {
        String entityType = model.entity().typeName();
        if (model.entity().idField().generatedId() == null) {
            out.append(indent).append("java.util.Collection<").append(entityType).append("> ")
                    .append(target).append(" = ").append(source)
                    .append(" == null ? java.util.List.of() : ").append(source).append(";\n");
            return;
        }
        out.append(indent).append("java.util.List<").append(entityType).append("> ")
                .append(target).append(";\n")
                .append(indent).append("if (").append(source).append(" == null || ").append(source)
                .append(".isEmpty()) {\n")
                .append(indent).append("    ").append(target).append(" = java.util.List.of();\n")
                .append(indent).append("} else {\n")
                .append(indent).append("    java.util.ArrayList<").append(entityType).append("> generated = new ")
                .append("java.util.ArrayList<>(").append(source).append(".size());\n")
                .append(indent).append("    for (").append(entityType).append(" entity : ").append(source).append(") {\n")
                .append(indent).append("        generated.add(ensureGeneratedId(entity));\n")
                .append(indent).append("    }\n")
                .append(indent).append("    ").append(target).append(" = generated;\n")
                .append(indent).append("}\n");
    }

    private void renderWarmMethod(StringBuilder out, RepositoryModel model, WarmMethod warm, RouteMethod source) {
        out.append("    @Override\n    public ").append(warm.returnType()).append(' ').append(warm.name()).append('(')
                .append(renderParameters(warm.parameters())).append(") {\n");
        String maxRows = warm.maxRowsParameter() == null
                ? String.valueOf(warm.maxRows())
                : warm.maxRowsParameter().name();
        out.append("        int resolvedMaxRows = ").append(maxRows).append(";\n")
                .append("        if (resolvedMaxRows <= 0 || resolvedMaxRows > ").append(warm.maxRows()).append(") {\n")
                .append("            throw new IllegalArgumentException(\"Warm route ")
                .append(escapeJava(warm.routeName())).append(" accepts between 1 and ")
                .append(warm.maxRows()).append(" rows\");\n        }\n")
                .append("        com.reactor.cachedb.core.repository.WindowRequest window = ")
                .append("com.reactor.cachedb.core.repository.WindowRequest.first(Math.min(resolvedMaxRows, 1000));\n");
        if (warm.targetParameter() != null) {
            out.append("        com.reactor.cachedb.starter.CacheWarmTarget cachedb$target = java.util.Objects.requireNonNull(")
                    .append(warm.targetParameter().name()).append(", \"target\");\n")
                    .append("        boolean cachedb$projectionsOnly = cachedb$target == ")
                    .append("com.reactor.cachedb.starter.CacheWarmTarget.PROJECTIONS_ONLY;\n");
        } else {
            out.append("        boolean cachedb$projectionsOnly = ").append(warm.projectionsOnly()).append(";\n");
        }
        out.append("        com.reactor.cachedb.core.query.QuerySpec query = build").append(capitalize(source.name()))
                .append("Query(").append(renderWarmQueryArguments(source, "window")).append(").limitTo(resolvedMaxRows);\n");
        out.append("        return com.reactor.cachedb.starter.CacheWarmPlan.builder(")
                .append(model.entity().bindingTypeName()).append(".METADATA.entityName())\n")
                .append("                .name(").append(quote(warm.routeName())).append(")\n")
                .append("                .querySpec(query)\n")
                .append("                .maxRows(resolvedMaxRows)\n")
                .append("                .forceImmediateProjectionRefresh(!cachedb$projectionsOnly)\n")
                .append("                .reindexQueryIndexes(!cachedb$projectionsOnly)\n")
                .append("                .projectionsOnly(cachedb$projectionsOnly)\n")
                .append("                .projectionName(")
                .append(source.projection() == null ? quote("") : source.projection().fieldName() + ".name()")
                .append(")\n")
                .append("                .coverage(").append(quote(source.routeName())).append(", ")
                .append(scopeExpression(effectiveWarmScope(warm, source))).append(", ")
                .append(warm.coverageTtlSeconds()).append("L)\n")
                .append("                .build();\n    }\n\n");
    }

    private String effectiveWarmScope(WarmMethod warm, RouteMethod source) {
        return warm.coverageScopeParameter().isBlank()
                ? source.coverageScopeParameter()
                : warm.coverageScopeParameter();
    }

    private String renderContract(RepositoryModel model, RouteMethod route) {
        return "com.reactor.cachedb.core.route.RouteCacheContract.builder()"
                + ".routeName(" + quote(route.routeName()) + ")"
                + ".entityName(" + model.entity().bindingTypeName() + ".METADATA.entityName())"
                + (route.projection() == null ? "" : ".projectionName("
                + route.projection().generatedTypeName() + ".PROJECTION.name()).projectionRequired(true)")
                + ".pageSize(" + route.pageSize() + ")"
                + ".hotWindow(" + route.hotWindow() + ")"
                + ".maxColdReadSize(0)"
                + ".memoryBudgetBytes(" + route.memoryBudgetBytes() + "L)"
                + ".strictMode(com.reactor.cachedb.core.route.RouteCacheStrictMode."
                + (route.strict() ? "FAIL_FAST" : "WARN") + ")"
                + ".sourceFallbackAllowed(false).build()";
    }

    private String renderBaseQuery(QueryModel query) {
        if (query.groups().isEmpty()) {
            return "com.reactor.cachedb.core.query.QuerySpec.builder().build()";
        }
        ArrayList<String> groups = new ArrayList<>();
        for (List<PredicateModel> predicates : query.groups()) {
            groups.add("com.reactor.cachedb.core.query.QueryGroup.and(" + predicates.stream()
                    .map(this::renderPredicate)
                    .reduce((left, right) -> left + ", " + right).orElse("") + ")");
        }
        String root = groups.size() == 1 ? groups.get(0)
                : "com.reactor.cachedb.core.query.QueryGroup.or(" + String.join(", ", groups) + ")";
        return "com.reactor.cachedb.core.query.QuerySpec.where(" + root + ")";
    }

    private String renderPredicate(PredicateModel predicate) {
        String method = switch (predicate.operator()) {
            case EQ -> "eq";
            case NE -> "ne";
            case GT -> "gt";
            case GTE -> "gte";
            case LT -> "lt";
            case LTE -> "lte";
            case IN -> "in";
            case CONTAINS -> "contains";
            case STARTS_WITH -> "startsWith";
        };
        String value;
        if (!predicate.parameter().isEmpty()) {
            value = predicate.parameter();
        } else if (predicate.operator() == CachePredicate.Operator.IN) {
            value = "java.util.List.of(" + predicate.constants().stream()
                    .map(item -> literal(item, predicate.constantType()))
                    .reduce((left, right) -> left + ", " + right).orElse("") + ")";
        } else {
            value = literal(predicate.constants().get(0), predicate.constantType());
        }
        return "com.reactor.cachedb.core.query.QueryFilter." + method + "("
                + quote(predicate.field().columnName()) + ", " + value + ")";
    }

    private String literal(String value, CachePredicate.ConstantType type) {
        return switch (type) {
            case STRING -> quote(value);
            case INTEGER -> "java.lang.Integer.valueOf(" + quote(value) + ")";
            case LONG -> "java.lang.Long.valueOf(" + quote(value) + ")";
            case DOUBLE -> "java.lang.Double.valueOf(" + quote(value) + ")";
            case DECIMAL -> "new java.math.BigDecimal(" + quote(value) + ")";
            case BOOLEAN -> "java.lang.Boolean.valueOf(" + quote(value) + ")";
        };
    }

    private String extractor(RepositoryModel model, RouteMethod route) {
        return route.projection() == null
                ? "this.columnAccessor"
                : "this." + route.projection().fieldName() + "ColumnAccessor";
    }

    private String renderBuilderParameters(RouteMethod route) {
        ArrayList<String> parameters = new ArrayList<>();
        requiredQueryParameters(route).forEach(parameter -> parameters.add(parameter.typeName() + " " + parameter.name()));
        parameters.add("com.reactor.cachedb.core.repository.WindowRequest window");
        return String.join(", ", parameters);
    }

    private String renderQueryArguments(RouteMethod route, String windowName) {
        ArrayList<String> arguments = new ArrayList<>();
        requiredQueryParameters(route).forEach(parameter -> arguments.add(parameter.name()));
        arguments.add(windowName);
        return String.join(", ", arguments);
    }

    private String renderWarmQueryArguments(RouteMethod source, String windowName) {
        ArrayList<String> arguments = new ArrayList<>();
        requiredQueryParameters(source).forEach(parameter -> arguments.add(parameter.name()));
        arguments.add(windowName);
        return String.join(", ", arguments);
    }

    private List<ParameterModel> requiredQueryParameters(RouteMethod route) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (List<PredicateModel> group : route.query().groups()) {
            for (PredicateModel predicate : group) {
                if (!predicate.parameter().isEmpty()) names.add(predicate.parameter());
            }
        }
        return route.parameters().stream().filter(parameter -> names.contains(parameter.name())).toList();
    }

    private String windowExpression(RouteMethod route) {
        QueryModel query = route.query();
        if (!query.windowParameter().isEmpty()) return query.windowParameter();
        if (!query.limitParameter().isEmpty()) {
            return "com.reactor.cachedb.core.repository.WindowRequest.first(" + query.limitParameter() + ")";
        }
        return windowConstant(route);
    }

    private String scopeExpression(String parameter) {
        return parameter == null || parameter.isBlank() ? quote("global") : "java.lang.String.valueOf(" + parameter + ")";
    }

    private String renderSpringConfiguration(RepositoryModel model) {
        String configurationName = simpleName(model.configurationQualifiedName());
        String implementationName = simpleName(model.implementationQualifiedName());
        return "package " + model.packageName() + ";\n\n"
                + "@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)\n"
                + "public class " + configurationName + " {\n"
                + "    @org.springframework.context.annotation.Bean(name = " + quote(model.springBeanName()) + ")\n"
                + "    public " + model.repositoryName() + " " + decapitalize(model.repositoryName())
                + "(com.reactor.cachedb.starter.CacheDatabase cacheDatabase) {\n"
                + "        return new " + implementationName + "(cacheDatabase);\n"
                + "    }\n"
                + "\n"
                + "    @org.springframework.context.annotation.Bean(name = "
                + quote(model.packageName() + "." + model.repositoryName() + ".routeCatalog") + ")\n"
                + "    public com.reactor.cachedb.core.route.RepositoryRouteCatalog "
                + decapitalize(model.repositoryName()) + "RouteCatalog() {\n"
                + "        return " + implementationName + ".routeCatalog();\n"
                + "    }\n"
                + "}\n";
    }

    private String renderRouteReferences(RepositoryModel model) {
        String className = model.repositoryName() + "CacheDbRoutes";
        String implementationName = simpleName(model.implementationQualifiedName());
        StringBuilder out = new StringBuilder(2_048);
        out.append("package ").append(model.packageName()).append(";\n\n")
                .append("/** Compile-time generated route references; no reflection or classpath scanning. */\n")
                .append("public final class ").append(className).append(" {\n")
                .append("    public static final com.reactor.cachedb.core.route.RepositoryRouteCatalog CATALOG = ")
                .append(implementationName).append(".routeCatalog();\n\n");
        ArrayList<String> methodNames = new ArrayList<>();
        model.routes().forEach(route -> methodNames.add(route.name()));
        model.sourceSqlMethods().forEach(route -> methodNames.add(route.name()));
        model.warmMethods().forEach(route -> methodNames.add(route.name()));
        model.lookupMethods().forEach(route -> methodNames.add(route.name()));
        model.commandMethods().forEach(route -> methodNames.add(route.name()));
        model.patchMethods().forEach(route -> methodNames.add(route.name()));
        for (int index = 0; index < methodNames.size(); index++) {
            out.append("    private static final com.reactor.cachedb.core.route.RepositoryRouteRef ROUTE_")
                    .append(index).append(" = CATALOG.requireMethod(")
                    .append(quote(methodNames.get(index))).append(");\n");
        }
        if (!methodNames.isEmpty()) {
            out.append('\n');
        }
        for (int index = 0; index < methodNames.size(); index++) {
            String methodName = methodNames.get(index);
            out.append("    public static com.reactor.cachedb.core.route.RepositoryRouteRef ")
                    .append(methodName).append("() {\n")
                    .append("        return ROUTE_").append(index).append(";\n")
                    .append("    }\n\n");
        }
        out.append("    private ").append(className).append("() {\n    }\n}\n");
        return out.toString();
    }

    private void renderRepositoryRouteCatalog(StringBuilder out, RepositoryModel model) {
        ArrayList<String> definitions = new ArrayList<>();
        for (RouteMethod route : model.routes()) {
            definitions.add(routeDefinition(
                    route.name(),
                    route.kind() == RouteKind.HOT ? "HOT" : "SOURCE",
                    route.routeName(),
                    projectionNameExpression(route.projection()),
                    route.pageSize(),
                    route.maxRows(),
                    route.hotWindow(),
                    route.queryTimeoutSeconds(),
                    route.memoryBudgetBytes(),
                    !route.coverageScopeParameter().isBlank(),
                    false,
                    route.kind() == RouteKind.HOT
                            ? "strict=" + route.strict() + ";return=" + (route.pageReturn() ? "page" : "window")
                            : "bounded-source;return=" + (route.pageReturn() ? "page" : "window"),
                    route.kind() == RouteKind.HOT ? route.population().name() : "NOT_APPLICABLE"
            ));
        }
        for (SourceSqlMethod sourceSql : model.sourceSqlMethods()) {
            definitions.add(routeDefinition(
                    sourceSql.name(), "SOURCE_SQL", sourceSql.name(),
                    projectionNameExpression(sourceSql.projection()),
                    0, sourceSql.maxRows(), 0, sourceSql.queryTimeoutSeconds(), 0L,
                    false, false, "bounded-read-only", "NOT_APPLICABLE"
            ));
        }
        for (WarmMethod warm : model.warmMethods()) {
            RouteMethod source = model.routes().stream()
                    .filter(route -> route.name().equals(warm.fromMethod()))
                    .findFirst()
                    .orElseThrow();
            definitions.add(routeDefinition(
                    warm.name(), "WARM", warm.routeName(), projectionNameExpression(source.projection()),
                    0, warm.maxRows(), source.hotWindow(), 0, 0L,
                    !effectiveWarmScope(warm, source).isBlank(), warm.projectionsOnly(),
                    "from=" + warm.fromMethod(), "NOT_APPLICABLE"
            ));
        }
        for (LookupMethod lookup : model.lookupMethods()) {
            definitions.add(routeDefinition(
                    lookup.name(), "LOOKUP", lookup.name(), quote(""),
                    0, lookup.relation().isBlank() ? 1 : lookup.maxRelationRows(), 0, 0, 0L,
                    false, false,
                    lookup.relation().isBlank() ? "point" : "relation=" + lookup.relation(),
                    "NOT_APPLICABLE"
            ));
        }
        for (CommandMethod command : model.commandMethods()) {
            definitions.add(routeDefinition(
                    command.name(), "COMMAND", command.name(), quote(""),
                    0, command.maxBatchSize(), 0, 0, 0L,
                    false, false,
                    "operation=" + command.operation() + ";acknowledgement=" + command.acknowledgement(),
                    "NOT_APPLICABLE"
            ));
        }
        for (PatchMethod patch : model.patchMethods()) definitions.add(routeDefinition(
                patch.name(), "COMMAND", patch.name(), quote(""), 0, 1, 0, 0, 0L,
                false, false, "operation=PATCH;acknowledgement=REDIS_ACCEPTED", "NOT_APPLICABLE"));
        for (AggregateMethod aggregate : model.aggregateMethods()) definitions.add(routeDefinition(
                aggregate.name(), "AGGREGATE", aggregate.name(), quote(""), 0,
                com.reactor.cachedb.core.query.QuerySpec.MAX_LIMIT, 0, 0, 0L,
                false, false, "function=" + aggregate.function() + ";field=" + aggregate.field() + ";scope=active-set", "NOT_APPLICABLE"));
        for (FacetMethod facet : model.facetMethods()) definitions.add(routeDefinition(
                facet.name(), "AGGREGATE", facet.name(), quote(""), 0, 256, 0, 0, 0L,
                false, false, "function=" + facet.function() + ";group=" + facet.group() + ";scope=active-set", "NOT_APPLICABLE"));

        out.append("    private static final com.reactor.cachedb.core.route.RepositoryRouteCatalog ROUTE_CATALOG = new ")
                .append("com.reactor.cachedb.core.route.RepositoryRouteCatalog(\n")
                .append("            ").append(quote(model.packageName() + "." + model.repositoryName())).append(",\n")
                .append("            ").append(quote(model.entity().typeName())).append(",\n");
        if (definitions.isEmpty()) {
            out.append("            java.util.List.of()\n");
        } else {
            out.append("            java.util.List.of(\n                    ")
                    .append(String.join(",\n                    ", definitions))
                    .append("\n            )\n");
        }
        out.append("    );\n\n")
                .append("    public static com.reactor.cachedb.core.route.RepositoryRouteCatalog routeCatalog() {\n")
                .append("        return ROUTE_CATALOG;\n")
                .append("    }\n\n");
    }

    private String routeDefinition(
            String methodName,
            String kind,
            String routeName,
            String projectionExpression,
            int pageSize,
            int maxRows,
            int hotWindow,
            int queryTimeoutSeconds,
            long memoryBudgetBytes,
            boolean coverageScoped,
            boolean projectionsOnly,
            String detail,
            String population
    ) {
        return "new com.reactor.cachedb.core.route.RepositoryRouteDefinition("
                + quote(methodName) + ", com.reactor.cachedb.core.route.RepositoryRouteKind." + kind + ", "
                + quote(routeName) + ", " + projectionExpression + ", "
                + pageSize + ", " + maxRows + ", " + hotWindow + ", " + queryTimeoutSeconds + ", "
                + memoryBudgetBytes + "L, " + coverageScoped + ", " + projectionsOnly + ", " + quote(detail)
                + ", com.reactor.cachedb.core.route.HotRoutePopulation." + population + ")";
    }

    private String projectionNameExpression(ProjectionModel projection) {
        return projection == null
                ? quote("")
                : projection.generatedTypeName() + ".PROJECTION.name()";
    }

    private TypeMirror resolveWindowItem(ExecutableElement method, String expectedContainer) {
        if (!(method.getReturnType() instanceof DeclaredType declared)
                || !processingEnv.getTypeUtils().erasure(declared).toString().equals(expectedContainer)
                || declared.getTypeArguments().size() != 1) {
            error(method, "Route method must return " + simpleName(expectedContainer) + "<T>");
            return null;
        }
        return declared.getTypeArguments().get(0);
    }

    private RouteReturn resolveRouteReturn(ExecutableElement method, String expectedContainer) {
        if (!(method.getReturnType() instanceof DeclaredType declared)
                || declared.getTypeArguments().size() != 1) {
            error(method, "Route method must return " + simpleName(expectedContainer) + "<T> or CursorPage<T>");
            return null;
        }
        String container = processingEnv.getTypeUtils().erasure(declared).toString();
        if (!container.equals(expectedContainer) && !container.equals(CURSOR_PAGE)) {
            error(method, "Route method must return " + simpleName(expectedContainer) + "<T> or CursorPage<T>");
            return null;
        }
        return new RouteReturn(declared.getTypeArguments().get(0), container.equals(CURSOR_PAGE));
    }

    private LinkedHashMap<String, ParameterModel> parameters(ExecutableElement method) {
        LinkedHashMap<String, ParameterModel> parameters = new LinkedHashMap<>();
        for (VariableElement parameter : method.getParameters()) {
            String name = parameter.getSimpleName().toString();
            parameters.put(name, new ParameterModel(name, parameter.asType().toString(), parameter.asType()));
        }
        return parameters;
    }

    private String renderParameters(List<ParameterModel> parameters) {
        return parameters.stream().map(parameter -> parameter.typeName() + " " + parameter.name())
                .reduce((left, right) -> left + ", " + right).orElse("");
    }

    private TypeMirror mirroredType(CacheRepository annotation) {
        try {
            annotation.entity();
            throw new IllegalStateException("Compiler did not expose @CacheRepository.entity as a type mirror");
        } catch (MirroredTypeException exception) {
            return exception.getTypeMirror();
        }
    }

    private TypeMirror mirroredProjection(HotRoute annotation) {
        try {
            annotation.projection();
            throw new IllegalStateException("Compiler did not expose @HotRoute.projection as a type mirror");
        } catch (MirroredTypeException exception) {
            return exception.getTypeMirror();
        }
    }

    private TypeMirror mirroredProjection(SourceRoute annotation) {
        try {
            annotation.projection();
            throw new IllegalStateException("Compiler did not expose @SourceRoute.projection as a type mirror");
        } catch (MirroredTypeException exception) {
            return exception.getTypeMirror();
        }
    }

    private TypeMirror mirroredProjection(SourceSql annotation) {
        try {
            annotation.projection();
            throw new IllegalStateException("Compiler did not expose @SourceSql.projection as a type mirror");
        } catch (MirroredTypeException exception) {
            return exception.getTypeMirror();
        }
    }

    private TypeMirror mirroredSource(CacheProjectionRecord annotation) {
        try {
            annotation.source();
            throw new IllegalStateException("Compiler did not expose @CacheProjectionRecord.source as a type mirror");
        } catch (MirroredTypeException exception) {
            return exception.getTypeMirror();
        }
    }

    private void writeSource(String qualifiedName, String source, Element origin) {
        try {
            JavaFileObject file = processingEnv.getFiler().createSourceFile(qualifiedName, origin);
            try (Writer writer = file.openWriter()) {
                writer.write(source);
            }
        } catch (IOException exception) {
            error(origin, "Could not generate " + qualifiedName + ": " + exception.getMessage());
        }
    }

    private void error(Element element, String message) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "[CacheDB] " + message, element);
    }

    private static String quote(String value) {
        String safe = value == null ? "" : value;
        return '"' + safe.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    private static String escapeJava(String value) {
        String quoted = quote(value);
        return quoted.substring(1, quoted.length() - 1);
    }

    private static String simpleName(String qualifiedName) {
        int separator = qualifiedName.lastIndexOf('.');
        return separator < 0 ? qualifiedName : qualifiedName.substring(separator + 1);
    }

    private static String capitalize(String value) {
        return value.isEmpty() ? value : Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }

    private static String decapitalize(String value) {
        return value.isEmpty() ? value : Character.toLowerCase(value.charAt(0)) + value.substring(1);
    }

    private enum RouteKind { HOT, SOURCE }

    private record FieldModel(
            String javaName,
            String columnName,
            TypeMirror type,
            boolean id,
            GeneratedIdModel generatedId,
            com.reactor.cachedb.annotations.CacheEncrypted encryption
    ) {
        String typeName() { return type.toString(); }
    }

    private record GeneratedIdModel(
            CacheGeneratedId.Strategy strategy,
            String sequence,
            int allocationSize
    ) {
    }

    private record EntityModel(
            TypeElement type,
            String typeName,
            String bindingTypeName,
            FieldModel idField,
            Map<String, FieldModel> fields
    ) {
    }

    private record ParameterModel(String name, String typeName, TypeMirror type) {
    }

    private record PredicateModel(
            FieldModel field,
            CachePredicate.Operator operator,
            String parameter,
            List<String> constants,
            CachePredicate.ConstantType constantType
    ) {
    }

    private record SortModel(FieldModel field, CacheOrder.Direction direction) {
    }

    private record QueryModel(
            List<List<PredicateModel>> groups,
            List<SortModel> sorts,
            String limitParameter,
            String windowParameter,
            int fixedLimit,
            String redisCompositeIndex,
            String redisScoreParameter,
            String redisIdParameter
    ) {
    }

    private record ProjectionModel(
            String typeName,
            String generatedTypeName,
            String fieldName,
            String repositoryFieldName
    ) {
    }

    private record RouteMethod(
            ExecutableElement element,
            String name,
            String returnType,
            boolean pageReturn,
            RouteKind kind,
            String routeName,
            List<ParameterModel> parameters,
            QueryModel query,
            ProjectionModel projection,
            int pageSize,
            int hotWindow,
            int maxRows,
            int queryTimeoutSeconds,
            long memoryBudgetBytes,
            String coverageScopeParameter,
            long maxStalenessSeconds,
            boolean strict,
            HotRoute.Population population
    ) {
    }

    private record RouteReturn(TypeMirror itemType, boolean pageReturn) {
    }

    private record WarmMethod(
            ExecutableElement element,
            String name,
            String returnType,
            String routeName,
            String fromMethod,
            List<ParameterModel> parameters,
            int maxRows,
            ParameterModel maxRowsParameter,
            ParameterModel targetParameter,
            String coverageScopeParameter,
            long coverageTtlSeconds,
            boolean projectionsOnly
    ) {
    }

    private record LookupMethod(
            String name,
            String returnType,
            List<ParameterModel> parameters,
            ParameterModel id,
            String relation,
            ParameterModel relationLimit,
            int fixedRelationLimit,
            int maxRelationRows
    ) {
    }

    private record SourceSqlMethod(
            String name,
            String returnType,
            List<ParameterModel> parameters,
            List<ParameterModel> bindings,
            String sql,
            int maxRows,
            int queryTimeoutSeconds,
            ProjectionModel projection
    ) {
    }

    private record CommandMethod(
            String name,
            String returnType,
            List<ParameterModel> parameters,
            ParameterModel primary,
            ParameterModel expectedVersion,
            CacheCommand.Operation operation,
            CacheCommand.Acknowledgement acknowledgement,
            int maxBatchSize,
            long durabilityTimeoutMillis
    ) {
    }

    private record RepositoryDefaultsModel(
            HotRoute.Population hotPopulation,
            int hotPageSize,
            int hotWindow,
            long hotMemoryBudgetBytes,
            long hotMaxStalenessSeconds,
            boolean hotStrict,
            int sourceMaxRows,
            int sourceTimeoutSeconds,
            int warmMaxRows
    ) {
        private static RepositoryDefaultsModel standard() {
            return new RepositoryDefaultsModel(
                    HotRoute.Population.ON_DEMAND,
                    100,
                    1_000,
                    0L,
                    300L,
                    true,
                    500,
                    30,
                    1_000
            );
        }
    }

    private record RepositoryModel(
            String packageName,
            String repositoryName,
            String implementationQualifiedName,
            String configurationQualifiedName,
            boolean springBean,
            String springBeanName,
            EntityModel entity,
            List<RouteMethod> routes,
            List<SourceSqlMethod> sourceSqlMethods,
            List<CommandMethod> commandMethods,
            List<PatchMethod> patchMethods,
            List<AggregateMethod> aggregateMethods,
            List<FacetMethod> facetMethods,
            List<WarmMethod> warmMethods,
            List<LookupMethod> lookupMethods,
            List<ProjectionModel> projections
    ) {
    }

    private record PatchMethod(String name, String returnType, List<ParameterModel> parameters,
            ParameterModel id, Map<String, ParameterModel> columns, Map<String, com.reactor.cachedb.annotations.CacheDelta> deltas) {}
    private record AggregateMethod(String name, String returnType, List<ParameterModel> parameters,
            String function, String field, Map<String, ParameterModel> filters) {}
    private record FacetMethod(String name, String returnType, List<ParameterModel> parameters,
            String function, String field, String group, Map<String, ParameterModel> filters, List<String> constants) {}
}
