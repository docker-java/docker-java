package com.github.dockerjava.guardrails;

import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.AuthConfigurations;
import com.github.dockerjava.api.model.DockerObject;
import com.google.common.reflect.TypeToken;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Creates a non-default value for any type used in the API module, so that guardrails also cover code that is added later.
 */
final class Samples {

    static final String TEXT = "sample-value";

    private Samples() {
    }

    static Object of(Type type) {
        List<Object> candidates = candidates(type);
        if (candidates.isEmpty()) {
            throw new IllegalStateException("Don't know how to create a " + type.getTypeName() + ", please teach Samples");
        }
        return candidates.get(0);
    }

    /**
     * @return values to try, at least one of which differs from any default
     */
    static List<Object> candidates(Type type) {
        return candidates(type, 0);
    }

    private static List<Object> candidates(Type type, int depth) {
        if (type instanceof ParameterizedType) {
            ParameterizedType parameterized = (ParameterizedType) type;
            Class<?> raw = (Class<?>) parameterized.getRawType();
            Type[] arguments = parameterized.getActualTypeArguments();
            if (Map.class.isAssignableFrom(raw)) {
                return each(arguments[1], depth, value -> Collections.singletonMap(first(arguments[0], depth), value));
            } else if (Set.class.isAssignableFrom(raw)) {
                return arguments[0] == String.class
                    ? Collections.singletonList(new LinkedHashSet<>(Arrays.asList(TEXT, "other-value")))
                    : each(arguments[0], depth, value -> new LinkedHashSet<>(Collections.singletonList(value)));
            } else if (raw.isAssignableFrom(List.class)) {
                return withDuplicates(each(arguments[0], depth, value -> new ArrayList<>(Collections.singletonList(value))),
                    list -> new ArrayList<>(Collections.nCopies(2, ((List<?>) list).get(0))));
            }
            return candidates(raw, depth);
        }
        if (!(type instanceof Class)) {
            return Collections.singletonList(TEXT);
        }
        Class<?> raw = (Class<?>) type;
        if (raw.isArray()) {
            return withDuplicates(each(raw.getComponentType(), depth, value -> {
                Object array = Array.newInstance(raw.getComponentType(), 1);
                Array.set(array, 0, value);
                return array;
            }), array -> {
                Object duplicates = Array.newInstance(raw.getComponentType(), 2);
                Array.set(duplicates, 0, Array.get(array, 0));
                Array.set(duplicates, 1, Array.get(array, 0));
                return duplicates;
            });
        } else if (raw == String.class || raw == Object.class) {
            return Collections.singletonList(TEXT);
        } else if (raw == Boolean.class || raw == boolean.class) {
            return Arrays.asList(true, false);
        } else if (raw == Integer.class || raw == int.class) {
            return Collections.singletonList(7);
        } else if (raw == Long.class || raw == long.class) {
            return Collections.singletonList(5_000_000_007L);
        } else if (raw == byte.class || raw == Byte.class) {
            return Collections.singletonList((byte) 7);
        } else if (raw == Double.class || raw == double.class) {
            return Collections.singletonList(7.25);
        } else if (raw.isEnum()) {
            return Arrays.asList((Object[]) raw.getEnumConstants());
        } else if (raw == AuthConfigurations.class) {
            AuthConfigurations configurations = new AuthConfigurations();
            configurations.addConfig(new AuthConfig().withRegistryAddress("registry").withUsername(TEXT).withPassword(TEXT));
            return Collections.singletonList(configurations);
        } else if (raw == InputStream.class) {
            return Arrays.asList(stream(TEXT), stream("other-value"));
        }
        return depth > 4 ? Collections.emptyList() : beans(raw, depth);
    }

    private static InputStream stream(String content) {
        return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
    }

    private static Object first(Type type, int depth) {
        return candidates(type, depth + 1).get(0);
    }

    private interface Wrapper {
        Object wrap(Object value);
    }

    private static List<Object> each(Type element, int depth, Wrapper wrapper) {
        List<Object> result = new ArrayList<>();
        candidates(element, depth + 1).forEach(value -> result.add(wrapper.wrap(value)));
        return result;
    }

    /**
     * Nobody promises that there are no duplicates.
     */
    private static List<Object> withDuplicates(List<Object> collections, Wrapper duplicate) {
        List<Object> result = new ArrayList<>(collections);
        if (!collections.isEmpty()) {
            result.add(duplicate.wrap(collections.get(0)));
        }
        return result;
    }

    static boolean hasDuplicates(Object value) {
        return value instanceof List ? ((List<?>) value).size() > 1
            : value != null && value.getClass().isArray() && Array.getLength(value) > 1;
    }

    private static List<Object> beans(Class<?> type, int depth) {
        List<Object> result = new ArrayList<>();
        if (Modifier.isAbstract(type.getModifiers())) {
            return result;
        }
        Constructor<?>[] constructors = type.getConstructors();
        Arrays.sort(constructors, Comparator.comparing((Constructor<?> it) -> -it.getParameterCount()).thenComparing(Constructor::toString));
        for (Constructor<?> constructor : constructors) {
            try {
                Object[] arguments = Arrays.stream(constructor.getGenericParameterTypes()).map(it -> first(it, depth)).toArray();
                Object bean = constructor.newInstance(arguments);
                boolean inner = type.isMemberClass() && !Modifier.isStatic(type.getModifiers());
                if (arguments.length == (inner ? 1 : 0)) {
                    Object filled = constructor.newInstance(arguments);
                    if (fill(filled, depth)) {
                        result.add(filled);
                    }
                }
                result.add(bean);
            } catch (ReflectiveOperationException | RuntimeException e) {
                // This constructor wants specific values, try the next one.
            }
        }
        return result;
    }

    /**
     * Sets every field and calls every {@code withX} method, which not all fields have, so that no property is left at its default.
     *
     * @return whether there was anything to fill
     */
    private static boolean fill(Object bean, int depth) {
        boolean filled = fillFields(bean, depth);
        List<Method> setters = setters(bean.getClass());
        for (Method method : setters) {
            try {
                method.invoke(bean, first(resolve(bean.getClass(), method.getGenericParameterTypes()[0]), depth));
            } catch (ReflectiveOperationException | RuntimeException e) {
                // Best effort, ModelGuardrailTest reports broken setters.
            }
        }
        return filled || !setters.isEmpty();
    }

    /**
     * @return the type that a type parameter of a generic superclass has in this class
     */
    static Type resolve(Class<?> owner, Type type) {
        return TypeToken.of(owner).resolveType(type).getType();
    }

    private static boolean fillFields(Object bean, int depth) {
        boolean filled = false;
        List<Field> fields = new ArrayList<>();
        // DockerObject only has the raw values, which would hide that a property is lost.
        for (Class<?> type = bean.getClass(); type != Object.class && type != DockerObject.class; type = type.getSuperclass()) {
            fields.addAll(Arrays.asList(type.getDeclaredFields()));
        }
        for (Field field : fields) {
            if (Modifier.isStatic(field.getModifiers()) || Modifier.isFinal(field.getModifiers()) || field.isSynthetic()) {
                continue;
            }
            List<Object> values = candidates(resolve(bean.getClass(), field.getGenericType()), depth + 1);
            if (!values.isEmpty()) {
                try {
                    field.setAccessible(true);
                    field.set(bean, values.get(0));
                    filled = true;
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        return filled;
    }

    static List<Method> setters(Class<?> type) {
        return setters(type, false);
    }

    /**
     * @return the {@code withX} methods with one parameter, or those with none or several
     */
    static List<Method> setters(Class<?> type, boolean others) {
        List<Method> setters = new ArrayList<>();
        for (Method method : type.getMethods()) {
            if (method.getName().startsWith("with")
                && (method.getParameterCount() == 1) != others
                && !Modifier.isStatic(method.getModifiers()) && !method.isBridge()) {
                setters.add(method);
            }
        }
        setters.sort(Comparator.comparing(Method::getName).thenComparing(it -> Arrays.toString(it.getParameterTypes())));
        return setters;
    }

    /**
     * @return the {@code withX} and {@code setX} methods with one parameter
     */
    static List<Method> allSetters(Class<?> type) {
        List<Method> setters = setters(type);
        Arrays.stream(type.getMethods())
            .filter(it -> it.getName().matches("set[A-Z].*") && it.getParameterCount() == 1)
            .filter(it -> !Modifier.isStatic(it.getModifiers()) && !it.isBridge())
            .sorted(Comparator.comparing(Method::getName).thenComparing(it -> Arrays.toString(it.getParameterTypes())))
            .forEach(setters::add);
        return setters;
    }
}
