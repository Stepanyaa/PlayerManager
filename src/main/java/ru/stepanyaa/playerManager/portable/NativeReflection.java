package ru.stepanyaa.playerManager.portable;

import java.lang.reflect.*;

public final class NativeReflection {
    private NativeReflection() {}

    private static Method method(Class<?> type, String name, Object[] arguments) {
        for (Class<?> parent : type.getInterfaces()) {
            Method found = method(parent, name, arguments);
            if (found != null) return found;
        }
        for (Method candidate : type.getMethods()) {
            if (!candidate.getName().equals(name)
                    || candidate.getParameterTypes().length != arguments.length) continue;
            boolean accepts = true;
            Class<?>[] parameters = candidate.getParameterTypes();
            for (int i = 0; i < parameters.length; i++)
                if (arguments[i] != null && !box(parameters[i]).isInstance(arguments[i]))
                    accepts = false;
            if (accepts && Modifier.isPublic(candidate.getDeclaringClass().getModifiers()))
                return candidate;
        }
        return type.getSuperclass() == null ? null : method(type.getSuperclass(), name, arguments);
    }

    private static Class<?> box(Class<?> type) {
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        if (type == boolean.class) return Boolean.class;
        if (type == double.class) return Double.class;
        return type;
    }

    public static Object call(Object target, String name, Object... args) {
        if (target == null) return null;
        try {
            Method method =
                    method(
                            target instanceof Class ? (Class<?>) target : target.getClass(),
                            name,
                            args);
            return method == null
                    ? null
                    : method.invoke(target instanceof Class ? null : target, args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("API call failed: " + name, e);
        }
    }

    public static Object first(Object target, String... names) {
        for (String name : names) {
            Object value = call(target, name);
            if (value != null) return value;
        }
        return null;
    }

    public static String skin(Object profile) {
        Object properties = first(profile, "getProperties", "properties");
        if (properties == null) return null;
        Object textures = call(properties, "get", "textures");
        if (textures == null) textures = properties;
        if (textures instanceof Iterable)
            for (Object property : (Iterable<?>) textures) {
                Object name = first(property, "getName", "name");
                if (name != null && !"textures".equals(String.valueOf(name))) continue;
                Object value = first(property, "getValue", "value");
                if (value instanceof String) return (String) value;
            }
        return null;
    }
}
