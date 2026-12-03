package yame.typechecker;

import yame.ast.*;
import yame.diagnostic.Diagnostic;
import yame.diagnostic.SourceSpan;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Resolves and verifies {@code @java_adapter("fqcn.method")} annotations on {@code extern fn}
 * declarations against the system classpath and {@code --classpath} entries.
 */
public final class JavaInteropResolver {
    private JavaInteropResolver() {}

    public record ResolvedJavaAdapter(
        String ownerInternalName,
        String ownerBinaryName,
        String methodName,
        String methodDescriptor,
        List<String> paramDescriptors,
        String returnDescriptor,
        boolean isInterface
    ) {}

    public static ResolvedJavaAdapter verifyAndResolve(
        FnDecl fn,
        List<Path> classpathEntries,
        TypeNormalizer normalizer,
        List<Diagnostic> diagnostics
    ) {
        List<Annotation> adapterAnns = new ArrayList<>();
        for (Annotation ann : fn.annotations()) {
            if ("java_adapter".equals(ann.name())) {
                adapterAnns.add(ann);
            }
        }

        if (!fn.isExtern()) {
            for (Annotation ann : adapterAnns) {
                diagnostics.add(Diagnostic.error(
                    "YAME-INTEROP-001",
                    "@java_adapter can only be used on 'extern fn' declarations",
                    ann.span() != null ? ann.span() : fn.span()
                ));
            }
            return null;
        }

        if (adapterAnns.isEmpty()) {
            diagnostics.add(Diagnostic.error(
                "YAME-INTEROP-001",
                "extern fn '" + fn.name() + "' requires @java_adapter(\"fqcn.method\")",
                fn.span()
            ));
            return null;
        }

        if (adapterAnns.size() > 1) {
            Annotation extra = adapterAnns.get(1);
            diagnostics.add(Diagnostic.error(
                "YAME-INTEROP-001",
                "Duplicate @java_adapter annotation on extern fn '" + fn.name() + "'",
                extra.span() != null ? extra.span() : fn.span()
            ));
            return null;
        }

        Annotation ann = adapterAnns.get(0);
        SourceSpan errSpan = ann.span() != null ? ann.span() : fn.span();
        if (ann.args().size() != 1 || ann.args().get(0) == null || ann.args().get(0).isBlank()) {
            diagnostics.add(Diagnostic.error(
                "YAME-INTEROP-001",
                "@java_adapter requires a single non-empty \"fqcn.method\" argument",
                errSpan
            ));
            return null;
        }

        String target = ann.args().get(0).trim();
        int lastDot = target.lastIndexOf('.');
        if (lastDot <= 0 || lastDot == target.length() - 1) {
            diagnostics.add(Diagnostic.error(
                "YAME-INTEROP-001",
                "Malformed @java_adapter target '" + target + "': expected \"fqcn.method\"",
                errSpan
            ));
            return null;
        }

        String className = target.substring(0, lastDot);
        String methodName = target.substring(lastDot + 1);
        if (!isValidQualifiedClassName(className) || !isValidJavaIdentifier(methodName)) {
            diagnostics.add(Diagnostic.error(
                "YAME-INTEROP-001",
                "Malformed @java_adapter target '" + target + "': invalid class or method name",
                errSpan
            ));
            return null;
        }

        List<Path> cp = classpathEntries != null ? classpathEntries : List.of();
        URL[] urls = new URL[cp.size()];
        for (int i = 0; i < cp.size(); i++) {
            try {
                urls[i] = cp.get(i).toUri().toURL();
            } catch (MalformedURLException e) {
                diagnostics.add(Diagnostic.error(
                    "YAME-INTEROP-003",
                    "Invalid classpath entry '" + cp.get(i) + "': " + e.getMessage(),
                    errSpan
                ));
                return null;
            }
        }

        try (URLClassLoader loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
            Class<?> clazz;
            try {
                clazz = Class.forName(className, false, loader);
            } catch (ClassNotFoundException | LinkageError | SecurityException e) {
                diagnostics.add(Diagnostic.error(
                    "YAME-INTEROP-003",
                    "Java adapter target class not found: " + className,
                    errSpan
                ));
                return null;
            }

            try {
                List<Method> matchingNameAndArity = new ArrayList<>();
                boolean sawSameNameMethod = false;
                for (Method m : clazz.getMethods()) {
                    if (m.getName().equals(methodName)) {
                        sawSameNameMethod = true;
                        if (Modifier.isPublic(m.getModifiers())
                            && Modifier.isStatic(m.getModifiers())
                            && m.getParameterCount() == fn.params().size()) {
                            matchingNameAndArity.add(m);
                        }
                    }
                }

                if (matchingNameAndArity.isEmpty()) {
                    String reason = sawSameNameMethod
                        ? "no public static method '" + methodName + "' with arity " + fn.params().size() + " on " + className
                        : "public static method '" + methodName + "' not found on " + className;
                    diagnostics.add(Diagnostic.error(
                        "YAME-INTEROP-003",
                        "Java adapter target invalid (" + target + "): " + reason,
                        errSpan
                    ));
                    return null;
                }

                matchingNameAndArity.sort(Comparator.comparing(Method::toGenericString));
                Method selected = null;
                int bestScore = Integer.MIN_VALUE;
                for (Method candidate : matchingNameAndArity) {
                    int score = compatibilityScore(fn, candidate, normalizer);
                    if (score > bestScore) {
                        bestScore = score;
                        selected = candidate;
                    }
                }

                if (selected == null || bestScore < 0) {
                    diagnostics.add(Diagnostic.error(
                        "YAME-INTEROP-003",
                        "Incompatible parameter or return type for @java_adapter(\"" + target + "\") on extern fn '" + fn.name() + "'",
                        errSpan
                    ));
                    return null;
                }

                List<String> paramDescs = new ArrayList<>(selected.getParameterCount());
                StringBuilder descSb = new StringBuilder("(");
                for (Class<?> pt : selected.getParameterTypes()) {
                    String d = pt.descriptorString();
                    paramDescs.add(d);
                    descSb.append(d);
                }
                String retDesc = selected.getReturnType().descriptorString();
                descSb.append(")").append(retDesc);

                return new ResolvedJavaAdapter(
                    clazz.getName().replace('.', '/'),
                    clazz.getName(),
                    selected.getName(),
                    descSb.toString(),
                    List.copyOf(paramDescs),
                    retDesc,
                    clazz.isInterface()
                );
            } catch (LinkageError | SecurityException e) {
                diagnostics.add(Diagnostic.error(
                    "YAME-INTEROP-003",
                    "Failed to inspect Java adapter target '" + target + "': " + e.getClass().getSimpleName()
                        + (e.getMessage() != null ? ": " + e.getMessage() : ""),
                    errSpan
                ));
                return null;
            }
        } catch (IOException e) {
            diagnostics.add(Diagnostic.error(
                "YAME-INTEROP-003",
                "Failed to inspect classpath for @java_adapter(\"" + target + "\"): " + e.getMessage(),
                errSpan
            ));
            return null;
        }
    }

    private static int compatibilityScore(FnDecl fn, Method method, TypeNormalizer normalizer) {
        Class<?>[] javaParams = method.getParameterTypes();
        int score = 0;
        for (int i = 0; i < fn.params().size(); i++) {
            int pScore = paramMatchScore(fn.params().get(i).type(), javaParams[i], normalizer);
            if (pScore < 0) return -1;
            score += pScore;
        }
        int rScore = returnMatchScore(fn.returnType(), method.getReturnType(), normalizer);
        if (rScore < 0) return -1;
        return score + rScore;
    }

    private static int paramMatchScore(TypeExpr yameType, Class<?> javaType, TypeNormalizer normalizer) {
        TypeExpr carrier = normalizer != null ? normalizer.unwrapToCarrier(yameType) : yameType;
        if (carrier == null) return -1;
        if (normalizer != null && normalizer.resolveTypeTarget(carrier) != null) return -1;
        return switch (carrier) {
            case SimpleTypeExpr s -> switch (s.name()) {
                case "Int" -> javaType == int.class ? 2 : (javaType == Integer.class ? 1 : -1);
                case "Long" -> javaType == long.class ? 2 : (javaType == Long.class ? 1 : -1);
                case "Float" -> javaType == float.class ? 2 : (javaType == Float.class ? 1 : -1);
                case "Double" -> javaType == double.class ? 2 : (javaType == Double.class ? 1 : -1);
                case "Bool" -> javaType == boolean.class ? 2 : (javaType == Boolean.class ? 1 : -1);
                case "String" -> javaType == String.class ? 2 : -1;
                default -> -1;
            };
            case GenericTypeExpr g -> {
                if ("Option".equals(g.name()) && g.typeArgs().size() == 1 && !javaType.isPrimitive()) {
                    yield boxedReferenceMatchScore(g.typeArgs().get(0), javaType, normalizer);
                }
                yield -1;
            }
            case UnitTypeExpr _, CapabilityTypeExpr _, CaptureSetTypeExpr _,
                 RefinedTypeExpr _, RangeTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> -1;
        };
    }

    private static int returnMatchScore(TypeExpr yameType, Class<?> javaType, TypeNormalizer normalizer) {
        return returnMatchScore(yameType, javaType, normalizer, true);
    }

    private static int returnMatchScore(TypeExpr yameType, Class<?> javaType, TypeNormalizer normalizer, boolean allowResult) {
        TypeExpr carrier = normalizer != null ? normalizer.unwrapToCarrier(yameType) : yameType;
        if (carrier == null) return -1;
        if (normalizer != null && normalizer.resolveTypeTarget(carrier) != null) return -1;
        return switch (carrier) {
            case UnitTypeExpr _ -> javaType == void.class ? 2 : -1;
            case SimpleTypeExpr s -> {
                if ("Unit".equals(s.name())) {
                    yield javaType == void.class ? 2 : -1;
                }
                yield switch (s.name()) {
                    case "Int" -> javaType == int.class ? 2 : (javaType == Integer.class ? 1 : -1);
                    case "Long" -> javaType == long.class ? 2 : (javaType == Long.class ? 1 : -1);
                    case "Float" -> javaType == float.class ? 2 : (javaType == Float.class ? 1 : -1);
                    case "Double" -> javaType == double.class ? 2 : (javaType == Double.class ? 1 : -1);
                    case "Bool" -> javaType == boolean.class ? 2 : (javaType == Boolean.class ? 1 : -1);
                    case "String" -> javaType == String.class ? 2 : -1;
                    default -> -1;
                };
            }
            case GenericTypeExpr g -> {
                if ("Option".equals(g.name()) && g.typeArgs().size() == 1 && javaType != void.class && !javaType.isPrimitive()) {
                    yield boxedReferenceMatchScore(g.typeArgs().get(0), javaType, normalizer);
                }
                if (allowResult && "Result".equals(g.name()) && g.typeArgs().size() == 2) {
                    TypeExpr errCarrier = normalizer != null ? normalizer.unwrapToCarrier(g.typeArgs().get(1)) : g.typeArgs().get(1);
                    if ((normalizer == null || normalizer.resolveTypeTarget(errCarrier) == null)
                        && errCarrier instanceof SimpleTypeExpr errSimple
                        && "AdapterError".equals(errSimple.name())) {
                        yield returnMatchScore(g.typeArgs().get(0), javaType, normalizer, false);
                    }
                }
                yield -1;
            }
            case CapabilityTypeExpr _, CaptureSetTypeExpr _,
                 RefinedTypeExpr _, RangeTypeExpr _, FunctionTypeExpr _, TupleTypeExpr _ -> -1;
        };
    }

    private static int boxedReferenceMatchScore(TypeExpr innerYameType, Class<?> javaType, TypeNormalizer normalizer) {
        TypeExpr inner = normalizer != null ? normalizer.unwrapToCarrier(innerYameType) : innerYameType;
        if (normalizer != null && normalizer.resolveTypeTarget(inner) != null) return -1;
        if (inner instanceof SimpleTypeExpr s) {
            return switch (s.name()) {
                case "Int" -> javaType == Integer.class ? 2 : -1;
                case "Long" -> javaType == Long.class ? 2 : -1;
                case "Float" -> javaType == Float.class ? 2 : -1;
                case "Double" -> javaType == Double.class ? 2 : -1;
                case "Bool" -> javaType == Boolean.class ? 2 : -1;
                case "String" -> javaType == String.class ? 2 : -1;
                default -> -1;
            };
        }
        return -1;
    }

    private static boolean isValidQualifiedClassName(String className) {
        String[] parts = className.split("\\.", -1);
        if (parts.length == 0) return false;
        for (String part : parts) {
            if (!isValidJavaIdentifier(part)) return false;
        }
        return true;
    }

    private static boolean isValidJavaIdentifier(String id) {
        if (id == null || id.isEmpty()) return false;
        if (!Character.isJavaIdentifierStart(id.charAt(0))) return false;
        for (int i = 1; i < id.length(); i++) {
            if (!Character.isJavaIdentifierPart(id.charAt(i))) return false;
        }
        return true;
    }
}
