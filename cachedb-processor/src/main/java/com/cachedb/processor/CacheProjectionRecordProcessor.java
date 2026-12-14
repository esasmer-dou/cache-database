package com.reactor.cachedb.processor;

import com.reactor.cachedb.annotations.CacheColumn;
import com.reactor.cachedb.annotations.CacheProjectionRecord;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.NestingKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.MirroredTypeException;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@SupportedAnnotationTypes("com.reactor.cachedb.annotations.CacheProjectionRecord")
public final class CacheProjectionRecordProcessor extends AbstractProcessor {

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        for (Element element : roundEnv.getElementsAnnotatedWith(CacheProjectionRecord.class)) {
            if (element.getKind() != ElementKind.RECORD) {
                processingEnv.getMessager().printMessage(
                        Diagnostic.Kind.ERROR,
                        "@CacheProjectionRecord can only be used on records",
                        element
                );
                continue;
            }
            TypeElement record = (TypeElement) element;
            if (record.getNestingKind() != NestingKind.TOP_LEVEL) {
                processingEnv.getMessager().printMessage(
                        Diagnostic.Kind.ERROR,
                        "@CacheProjectionRecord requires a top-level record",
                        record
                );
                continue;
            }
            List<Component> components = resolveComponents(record);
            if (components != null) {
                writeSchema(record, components);
                ProjectionSource source = resolveProjectionSource(record, components);
                if (source != null) {
                    writeProjection(record, components, source);
                }
            }
        }
        return true;
    }

    private List<Component> resolveComponents(TypeElement record) {
        ArrayList<Component> components = new ArrayList<>();
        java.util.HashSet<String> columns = new java.util.HashSet<>();
        for (RecordComponentElement component : record.getRecordComponents()) {
            CacheColumn cacheColumn = component.getAnnotation(CacheColumn.class);
            String column = cacheColumn == null
                    ? toSnakeCase(component.getSimpleName().toString())
                    : cacheColumn.value().trim();
            if (!column.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                processingEnv.getMessager().printMessage(
                        Diagnostic.Kind.ERROR,
                        "Projection column must be a safe SQL identifier: " + column,
                        component
                );
                return null;
            }
            if (!columns.add(column)) {
                processingEnv.getMessager().printMessage(
                        Diagnostic.Kind.ERROR,
                        "Projection column is declared more than once: " + column,
                        component
                );
                return null;
            }
            String type = component.asType().toString();
            ColumnCodec codec = ColumnCodec.forType(type);
            if (codec == null) {
                processingEnv.getMessager().printMessage(
                        Diagnostic.Kind.ERROR,
                        "Unsupported @CacheProjectionRecord component type: " + type,
                        component
                );
                return null;
            }
            components.add(new Component(component.getSimpleName().toString(), column, type, codec));
        }
        if (components.isEmpty()) {
            processingEnv.getMessager().printMessage(
                    Diagnostic.Kind.ERROR,
                    "@CacheProjectionRecord requires at least one component",
                    record
            );
            return null;
        }
        return List.copyOf(components);
    }

    private ProjectionSource resolveProjectionSource(TypeElement record, List<Component> components) {
        CacheProjectionRecord annotation = record.getAnnotation(CacheProjectionRecord.class);
        TypeMirror sourceType;
        try {
            annotation.source();
            return null;
        } catch (MirroredTypeException exception) {
            sourceType = exception.getTypeMirror();
        }
        if (sourceType.toString().equals(Void.class.getCanonicalName())) {
            return null;
        }
        Element sourceElement = processingEnv.getTypeUtils().asElement(sourceType);
        if (!(sourceElement instanceof TypeElement source)) {
            error(record, "Projection source must be a concrete entity type");
            return null;
        }
        String idComponent = annotation.id().trim();
        if (idComponent.isEmpty()) {
            error(record, "@CacheProjectionRecord id is required when source is configured");
            return null;
        }
        Component id = components.stream()
                .filter(component -> component.name().equals(idComponent))
                .findFirst()
                .orElse(null);
        if (id == null) {
            error(record, "Projection id component does not exist: " + idComponent);
            return null;
        }

        Map<String, SourceField> byName = new HashMap<>();
        Map<String, SourceField> byColumn = new HashMap<>();
        if (source.getKind() == ElementKind.RECORD) {
            for (RecordComponentElement component : source.getRecordComponents()) {
                String fieldName = component.getSimpleName().toString();
                CacheColumn column = component.getAnnotation(CacheColumn.class);
                com.reactor.cachedb.annotations.CacheId sourceId = component.getAnnotation(com.reactor.cachedb.annotations.CacheId.class);
                String columnName = sourceId != null ? sourceId.column()
                        : column == null ? toSnakeCase(fieldName) : column.value().trim();
                SourceField sourceField = new SourceField(fieldName, columnName, component.asType().toString(), true);
                byName.put(fieldName, sourceField);
                byColumn.put(columnName, sourceField);
            }
        } else {
            for (Element enclosed : source.getEnclosedElements()) {
                if (!(enclosed instanceof VariableElement field) || enclosed.getKind() != ElementKind.FIELD) {
                    continue;
                }
                String fieldName = field.getSimpleName().toString();
                CacheColumn column = field.getAnnotation(CacheColumn.class);
                com.reactor.cachedb.annotations.CacheId sourceId = field.getAnnotation(com.reactor.cachedb.annotations.CacheId.class);
                String columnName = sourceId != null ? sourceId.column()
                        : column == null ? toSnakeCase(fieldName) : column.value().trim();
                SourceField sourceField = new SourceField(fieldName, columnName, field.asType().toString(), false);
                byName.put(fieldName, sourceField);
                byColumn.put(columnName, sourceField);
            }
        }

        String factoryMethod = annotation.factoryMethod().trim();
        ArrayList<SourceField> mapping = new ArrayList<>(components.size());
        if (factoryMethod.isEmpty()) {
            for (Component component : components) {
                SourceField field = byName.get(component.name());
                if (field == null) {
                    field = byColumn.get(component.column());
                }
                if (field == null) {
                    error(record, "Projection component has no matching source field: " + component.name());
                    return null;
                }
                if (!compatibleTypes(field.type(), component.type())) {
                    error(record, "Projection component type does not match source field "
                            + field.name() + ": " + field.type() + " -> " + component.type());
                    return null;
                }
                mapping.add(field);
            }
        } else if (!validateFactoryMethod(record, source, factoryMethod)) {
            return null;
        }

        ArrayList<String> rankedBy = new ArrayList<>();
        for (String column : annotation.rankedBy()) {
            String normalized = column == null ? "" : column.trim();
            if (!normalized.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                error(record, "Projection rankedBy value must be a safe column identifier: " + normalized);
                return null;
            }
            rankedBy.add(normalized);
        }
        String projectionName = annotation.name().isBlank()
                ? toKebabCase(record.getSimpleName().toString())
                : annotation.name().trim();
        if (!projectionName.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            error(record, "Projection name contains unsupported characters: " + projectionName);
            return null;
        }
        return new ProjectionSource(
                source.getQualifiedName().toString(),
                id,
                List.copyOf(mapping),
                projectionName,
                List.copyOf(rankedBy),
                factoryMethod,
                annotation.refresh()
        );
    }

    private boolean validateFactoryMethod(TypeElement record, TypeElement source, String factoryMethod) {
        if (!factoryMethod.matches("[A-Za-z_$][A-Za-z0-9_$]*")) {
            error(record, "Projection factoryMethod is not a safe Java method name: " + factoryMethod);
            return false;
        }
        boolean found = record.getEnclosedElements().stream()
                .filter(element -> element.getKind() == ElementKind.METHOD)
                .map(ExecutableElement.class::cast)
                .anyMatch(method -> method.getSimpleName().contentEquals(factoryMethod)
                        && method.getModifiers().contains(Modifier.STATIC)
                        && method.getModifiers().contains(Modifier.PUBLIC)
                        && method.getParameters().size() == 1
                        && processingEnv.getTypeUtils().isSameType(
                                method.getParameters().get(0).asType(), source.asType())
                        && processingEnv.getTypeUtils().isSameType(method.getReturnType(), record.asType()));
        if (!found) {
            error(record, "Projection factoryMethod must be public static " + record.getSimpleName()
                    + " " + factoryMethod + "(" + source.getSimpleName() + ")");
        }
        return found;
    }

    private void writeSchema(TypeElement record, List<Component> components) {
        String packageName = processingEnv.getElementUtils().getPackageOf(record).getQualifiedName().toString();
        String recordName = record.getSimpleName().toString();
        String generatedName = recordName + "ProjectionSchema";
        int fieldCount = components.size();
        StringBuilder source = new StringBuilder();
        source.append("package ").append(packageName).append(";\n\n");
        source.append("import com.reactor.cachedb.core.codec.BinaryPayloadCodec;\n");
        source.append("import com.reactor.cachedb.core.projection.ProjectionSchema;\n\n");
        source.append("public final class ").append(generatedName).append(" {\n");
        source.append("    private static final ProjectionSchema.DirectBinaryCodec<").append(recordName).append("> DIRECT = new ProjectionSchema.DirectBinaryCodec<>() {\n");
        source.append("        @Override\n");
        source.append("        public byte[] toWireBytes(").append(recordName).append(" projection) {\n");
        source.append("            var writer = BinaryPayloadCodec.typedWriter(").append(fieldCount).append(", ").append(fieldCount * 16).append(");\n");
        for (int index = 0; index < fieldCount; index++) {
            Component component = components.get(index);
            source.append("            ").append(binaryWriteCall(component, index, "writer")).append('\n');
        }
        source.append("            return writer.toByteArray();\n");
        source.append("        }\n\n");
        source.append("        @Override\n");
        source.append("        public ").append(recordName).append(" fromWireBytes(byte[] wire, int offset, int length) {\n");
        source.append("            var reader = BinaryPayloadCodec.typedReader(wire, offset, length, ").append(fieldCount).append(");\n");
        for (int index = 0; index < fieldCount; index++) {
            Component component = components.get(index);
            source.append("            ").append(component.type()).append(" val").append(index)
                    .append(" = ").append(binaryReadCall(component, index, "reader")).append(";\n");
        }
        source.append("            reader.finish();\n");
        source.append("            return new ").append(recordName).append("(");
        for (int index = 0; index < fieldCount; index++) {
            if (index > 0) source.append(", ");
            source.append("val").append(index);
        }
        source.append(");\n");
        source.append("        }\n\n");
        source.append("        @Override\n");
        source.append("        public String toBinaryRedisValue(").append(recordName).append(" projection) {\n");
        source.append("            var writer = BinaryPayloadCodec.typedStringWriter(").append(fieldCount).append(", ").append(fieldCount * 16).append(");\n");
        for (int index = 0; index < fieldCount; index++) {
            Component component = components.get(index);
            source.append("            ").append(binaryWriteCall(component, index, "writer")).append('\n');
        }
        source.append("            return writer.toString();\n");
        source.append("        }\n\n");
        source.append("        @Override\n");
        source.append("        public ").append(recordName).append(" fromBinaryRedisValue(String encoded) {\n");
        source.append("            var reader = BinaryPayloadCodec.typedStringReader(encoded, ").append(fieldCount).append(");\n");
        for (int index = 0; index < fieldCount; index++) {
            Component component = components.get(index);
            source.append("            ").append(component.type()).append(" val").append(index)
                    .append(" = ").append(binaryReadCall(component, index, "reader")).append(";\n");
        }
        source.append("            reader.finish();\n");
        source.append("            return new ").append(recordName).append("(");
        for (int index = 0; index < fieldCount; index++) {
            if (index > 0) source.append(", ");
            source.append("val").append(index);
        }
        source.append(");\n");
        source.append("        }\n\n");
        source.append("        @Override\n");
        source.append("        public Object columnValue(").append(recordName).append(" projection, String columnName) {\n");
        source.append("            return switch (columnName) {\n");
        for (Component component : components) {
            source.append("                case \"").append(component.column()).append("\" -> projection.")
                    .append(component.name()).append("();\n");
        }
        source.append("                default -> null;\n");
        source.append("            };\n");
        source.append("        }\n");
        source.append("    };\n\n");
        source.append("    public static final ProjectionSchema<").append(recordName).append("> SCHEMA =\n");
        source.append("            ProjectionSchema.<").append(recordName).append(">builder()\n");
        for (Component component : components) {
            source.append("                    .").append(component.codec().builderMethod())
                    .append("(\"").append(component.column()).append("\", ")
                    .append(recordName).append("::").append(component.name()).append(")\n");
        }
        source.append("                    .decodeWith(row -> new ").append(recordName).append("(\n");
        for (int index = 0; index < components.size(); index++) {
            Component component = components.get(index);
            source.append("                            row.").append(component.codec().rowMethod())
                    .append("(\"").append(component.column()).append("\")")
                    .append(index == components.size() - 1 ? "\n" : ",\n");
        }
        source.append("                    ))\n");
        source.append("                    .directBinaryCodec(DIRECT)\n");
        source.append("                    .build();\n\n");
        source.append("    private ").append(generatedName).append("() {\n");
        source.append("    }\n");
        source.append("}\n");

        try {
            JavaFileObject file = processingEnv.getFiler().createSourceFile(
                    packageName + "." + generatedName,
                    record
            );
            try (Writer writer = file.openWriter()) {
                writer.write(source.toString());
            }
        } catch (IOException exception) {
            processingEnv.getMessager().printMessage(
                    Diagnostic.Kind.ERROR,
                    "Could not generate projection schema: " + exception.getMessage(),
                    record
            );
        }
    }

    private String binaryWriteCall(Component component, int ordinal, String writerVar) {
        String access = "projection." + component.name() + "()";
        return switch (component.type()) {
            case "java.lang.String" -> writerVar + ".writeString(" + ordinal + ", " + access + ");";
            case "long" -> writerVar + ".writeLong(" + ordinal + ", " + access + ");";
            case "java.lang.Long" -> writerVar + ".writeBoxedLong(" + ordinal + ", " + access + ");";
            case "int" -> writerVar + ".writeInt(" + ordinal + ", " + access + ");";
            case "java.lang.Integer" -> writerVar + ".writeBoxedInt(" + ordinal + ", " + access + ");";
            case "short" -> writerVar + ".writeShort(" + ordinal + ", " + access + ");";
            case "java.lang.Short" -> writerVar + ".writeBoxedShort(" + ordinal + ", " + access + ");";
            case "double" -> writerVar + ".writeDouble(" + ordinal + ", " + access + ");";
            case "java.lang.Double" -> writerVar + ".writeBoxedDouble(" + ordinal + ", " + access + ");";
            case "float" -> writerVar + ".writeFloat(" + ordinal + ", " + access + ");";
            case "java.lang.Float" -> writerVar + ".writeBoxedFloat(" + ordinal + ", " + access + ");";
            case "boolean" -> writerVar + ".writeBoolean(" + ordinal + ", " + access + ");";
            case "java.lang.Boolean" -> writerVar + ".writeBoxedBoolean(" + ordinal + ", " + access + ");";
            case "java.math.BigDecimal" -> writerVar + ".writeBigDecimal(" + ordinal + ", " + access + ");";
            case "java.util.UUID" -> writerVar + ".writeUuid(" + ordinal + ", " + access + ");";
            case "java.time.Instant" -> writerVar + ".writeInstant(" + ordinal + ", " + access + ");";
            case "java.time.LocalDate" -> writerVar + ".writeLocalDate(" + ordinal + ", " + access + ");";
            case "java.time.LocalDateTime" -> writerVar + ".writeLocalDateTime(" + ordinal + ", " + access + ");";
            case "java.time.LocalTime" -> writerVar + ".writeLocalTime(" + ordinal + ", " + access + ");";
            default -> throw new IllegalArgumentException("Unsupported projection binary type: " + component.type());
        };
    }

    private String binaryReadCall(Component component, int ordinal, String readerVar) {
        return switch (component.type()) {
            case "java.lang.String" -> readerVar + ".readString(" + ordinal + ")";
            case "long" -> readerVar + ".readPrimitiveLong(" + ordinal + ")";
            case "java.lang.Long" -> readerVar + ".readBoxedLong(" + ordinal + ")";
            case "int" -> readerVar + ".readPrimitiveInt(" + ordinal + ")";
            case "java.lang.Integer" -> readerVar + ".readBoxedInt(" + ordinal + ")";
            case "short" -> readerVar + ".readPrimitiveShort(" + ordinal + ")";
            case "java.lang.Short" -> readerVar + ".readBoxedShort(" + ordinal + ")";
            case "double" -> readerVar + ".readPrimitiveDouble(" + ordinal + ")";
            case "java.lang.Double" -> readerVar + ".readBoxedDouble(" + ordinal + ")";
            case "float" -> readerVar + ".readPrimitiveFloat(" + ordinal + ")";
            case "java.lang.Float" -> readerVar + ".readBoxedFloat(" + ordinal + ")";
            case "boolean" -> readerVar + ".readPrimitiveBoolean(" + ordinal + ")";
            case "java.lang.Boolean" -> readerVar + ".readBoxedBoolean(" + ordinal + ")";
            case "java.math.BigDecimal" -> readerVar + ".readBigDecimal(" + ordinal + ")";
            case "java.util.UUID" -> readerVar + ".readUuid(" + ordinal + ")";
            case "java.time.Instant" -> readerVar + ".readInstant(" + ordinal + ")";
            case "java.time.LocalDate" -> readerVar + ".readLocalDate(" + ordinal + ")";
            case "java.time.LocalDateTime" -> readerVar + ".readLocalDateTime(" + ordinal + ")";
            case "java.time.LocalTime" -> readerVar + ".readLocalTime(" + ordinal + ")";
            default -> throw new IllegalArgumentException("Unsupported projection binary type: " + component.type());
        };
    }

    private void writeProjection(
            TypeElement record,
            List<Component> components,
            ProjectionSource projection
    ) {
        String packageName = processingEnv.getElementUtils().getPackageOf(record).getQualifiedName().toString();
        String recordName = record.getSimpleName().toString();
        String generatedName = recordName + "Projection";
        StringBuilder source = new StringBuilder();
        source.append("package ").append(packageName).append(";\n\n");
        source.append("import com.reactor.cachedb.core.projection.EntityProjection;\n\n");
        source.append("public final class ").append(generatedName).append(" {\n");
        source.append("    public static final EntityProjection<")
                .append(projection.sourceType()).append(", ").append(recordName).append(", ")
                .append(projection.id().type()).append("> PROJECTION =\n");
        source.append("            EntityProjection.<")
                .append(projection.sourceType()).append(", ").append(recordName).append(", ")
                .append(projection.id().type()).append(">of(\n");
        source.append("                    \"").append(projection.name()).append("\",\n");
        source.append("                    ").append(recordName).append("ProjectionSchema.SCHEMA,\n");
        source.append("                    ").append(recordName).append("::")
                .append(projection.id().name()).append(",\n");
        source.append("                    ").append(generatedName).append("::fromEntity\n");
        source.append("            )");
        if (!projection.rankedBy().isEmpty()) {
            source.append(".rankedBy(");
            for (int index = 0; index < projection.rankedBy().size(); index++) {
                if (index > 0) {
                    source.append(", ");
                }
                source.append("\"").append(projection.rankedBy().get(index)).append("\"");
            }
            source.append(")");
        }
        if (projection.refresh() == CacheProjectionRecord.Refresh.ASYNC) {
            source.append(".asyncRefresh()");
        }
        source.append(";\n\n");
        source.append("    public static ").append(recordName).append(" fromEntity(")
                .append(projection.sourceType()).append(" entity) {\n");
        if (!projection.factoryMethod().isEmpty()) {
            source.append("        return ").append(recordName).append('.').append(projection.factoryMethod())
                    .append("(entity);\n");
        } else {
            source.append("        return new ").append(recordName).append("(\n");
            for (int index = 0; index < projection.mapping().size(); index++) {
                SourceField field = projection.mapping().get(index);
                source.append("                entity.").append(field.name()).append(field.accessorMethod() ? "()" : "")
                        .append(index == projection.mapping().size() - 1 ? "\n" : ",\n");
            }
            source.append("        );\n");
        }
        source.append("    }\n\n");
        source.append("    private ").append(generatedName).append("() {\n");
        source.append("    }\n");
        source.append("}\n");

        try {
            JavaFileObject file = processingEnv.getFiler().createSourceFile(
                    packageName + "." + generatedName,
                    record
            );
            try (Writer writer = file.openWriter()) {
                writer.write(source.toString());
            }
        } catch (IOException exception) {
            error(record, "Could not generate entity projection: " + exception.getMessage());
        }
    }

    private boolean compatibleTypes(String sourceType, String projectionType) {
        return boxed(sourceType).equals(boxed(projectionType));
    }

    private String boxed(String type) {
        return switch (type) {
            case "long" -> "java.lang.Long";
            case "int" -> "java.lang.Integer";
            case "double" -> "java.lang.Double";
            case "boolean" -> "java.lang.Boolean";
            default -> type;
        };
    }

    private String toKebabCase(String value) {
        StringBuilder result = new StringBuilder(value.length() + 4);
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (Character.isUpperCase(character) && index > 0) {
                result.append('-');
            }
            result.append(Character.toLowerCase(character));
        }
        return result.toString();
    }

    private void error(Element element, String message) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, message, element);
    }

    private String toSnakeCase(String value) {
        StringBuilder result = new StringBuilder(value.length() + 4);
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (Character.isUpperCase(character) && index > 0) {
                result.append('_');
            }
            result.append(Character.toLowerCase(character));
        }
        return result.toString();
    }

    private record Component(String name, String column, String type, ColumnCodec codec) {
    }

    private record SourceField(String name, String column, String type, boolean accessorMethod) {
    }

    private record ProjectionSource(
            String sourceType,
            Component id,
            List<SourceField> mapping,
            String name,
            List<String> rankedBy,
            String factoryMethod,
            CacheProjectionRecord.Refresh refresh
    ) {
    }

    private enum ColumnCodec {
        STRING("stringColumn", "string"),
        LONG("longColumn", "longValue"),
        INTEGER("integerColumn", "integer"),
        SHORT("shortColumn", "shortValue"),
        DOUBLE("doubleColumn", "doubleValue"),
        FLOAT("floatColumn", "floatValue"),
        BOOLEAN("booleanColumn", "booleanValue"),
        DECIMAL("decimalColumn", "decimal"),
        UUID_VALUE("uuidColumn", "uuid"),
        INSTANT("instantColumn", "instant"),
        LOCAL_DATE("localDateColumn", "localDate"),
        LOCAL_DATE_TIME("localDateTimeColumn", "localDateTime"),
        LOCAL_TIME("localTimeColumn", "localTime");

        private final String builderMethod;
        private final String rowMethod;

        ColumnCodec(String builderMethod, String rowMethod) {
            this.builderMethod = builderMethod;
            this.rowMethod = rowMethod;
        }

        String builderMethod() {
            return builderMethod;
        }

        String rowMethod() {
            return rowMethod;
        }

        static ColumnCodec forType(String type) {
            return switch (type) {
                case "java.lang.String" -> STRING;
                case "long", "java.lang.Long" -> LONG;
                case "int", "java.lang.Integer" -> INTEGER;
                case "short", "java.lang.Short" -> SHORT;
                case "double", "java.lang.Double" -> DOUBLE;
                case "float", "java.lang.Float" -> FLOAT;
                case "boolean", "java.lang.Boolean" -> BOOLEAN;
                case "java.math.BigDecimal" -> DECIMAL;
                case "java.util.UUID" -> UUID_VALUE;
                case "java.time.Instant" -> INSTANT;
                case "java.time.LocalDate" -> LOCAL_DATE;
                case "java.time.LocalDateTime" -> LOCAL_DATE_TIME;
                case "java.time.LocalTime" -> LOCAL_TIME;
                default -> null;
            };
        }
    }
}
