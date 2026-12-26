package com.mobiinfer.demo.agent.extend

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Constructor
import java.util.concurrent.ConcurrentHashMap
import java.lang.reflect.Executable
import java.lang.reflect.Method

/**
 * The classes a plugin may not reach through the generic bridge. It is
 * hygiene, not a sandbox: the bridge runs inside the app, so a plugin allowed
 * to use it can do what the app can. Kept out are the app's own classes and
 * Java's ways into the process, so an ordinary slip cannot do real damage.
 */
object ClassPolicy {

    private val DENIED = listOf(
        "java.lang.reflect.", "java.lang.invoke.", "java.lang.Runtime", "java.lang.ProcessBuilder", "java.lang.ProcessHandle",
        "java.lang.Process", "java.lang.ClassLoader", "java.lang.Class", "java.lang.System", "java.lang.Compiler",
        "dalvik.", "com.mobiinfer.", "javax.tools.", "javax.script.", "android.app.ActivityThread", "android.app.Instrumentation",
        "android.os.ServiceManager",
        // The ways to the key that seals the secrets, so that no plugin reads them by unlocking them itself.
        "java.security.Key", "java.security.Security", "android.security.keystore.", "android.security.KeyStore",
    )

    fun allows(className: String): Boolean = className.isNotBlank() && DENIED.none { className == it || className.startsWith(it) }

    /** The class called [className], when the bridge may reach it; throws with a message otherwise. */
    internal fun load(className: String): Class<*> {
        if (!allows(className)) throw IllegalArgumentException(refusal(className))
        return try {
            Class.forName(className)
        } catch (e: ClassNotFoundException) {
            throw IllegalArgumentException("There is no class named \"$className\"")
        }
    }

    /** Per class, once: the class up its line that is kept out of reach, or empty for none. */
    private val verdicts = ConcurrentHashMap<String, String>()

    /**
     * The same check for something that came back from a call, by what it is:
     * a class loader's subclass is a class loader. Throws, naming that class,
     * when it must not go on.
     */
    internal fun check(value: Any) {
        val refused = verdicts.getOrPut(value.javaClass.name) { firstRefused(value.javaClass) ?: "" }
        if (refused.isNotEmpty()) throw IllegalArgumentException(refusal(refused))
    }

    private fun firstRefused(type: Class<*>): String? {
        var upper: Class<*>? = type
        while (upper != null) {
            if (!allows(upper.name)) return upper.name
            upper.interfaces.firstNotNullOfOrNull { firstRefused(it) }?.let { return it }
            upper = upper.superclass
        }
        return null
    }

    private fun refusal(className: String): String =
        "The bridge does not reach $className. Use mobi.device for what the phone does, or another class."
}

/**
 * Calls on Android's own classes for a plugin: the generic side of the device
 * bridge, `mobi.android`. What a script sends arrives as JSON; what comes
 * back is JSON too, except an object that has no plain form, which stays here
 * and goes back as a handle the script can call on later.
 *
 * Handle 0 is [root], the app itself, given at construction. Not
 * thread-safe: the engine that owns one calls it one call at a time.
 */
class Reflector(private val root: Any? = null) {

    /** A number the script holds for an object kept here. */
    class Handle internal constructor(val id: Int)

    private val objects = object : LinkedHashMap<Int, Any>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Any>?): Boolean = size > MAX_HANDLES
    }
    private var nextHandle = 1

    /** A new object of [className], made with the constructor its arguments fit. */
    fun construct(className: String, args: List<Any?>): Any? {
        val type = ClassPolicy.load(className)
        val (constructor, values) = pick(type.constructors.toList(), args, { it.parameterTypes }, type.simpleName)
        return out(invokeMember(constructor, null, values))
    }

    /** Calls a static method of [className]. */
    fun callStatic(className: String, method: String, args: List<Any?>): Any? {
        val type = ClassPolicy.load(className)
        return out(call(type, null, method, args))
    }

    /** Calls a method of the object behind [handle]. */
    fun callOn(handle: Int, method: String, args: List<Any?>): Any? {
        val target = objectAt(handle)
        return out(call(target.javaClass, target, method, args))
    }

    /** Reads a public field: of the object behind [handle], or, for null, a static one of [className]. */
    fun field(handle: Int?, className: String?, name: String): Any? {
        val (owner, target) = when {
            handle != null -> objectAt(handle).let { it.javaClass to it }
            className != null -> ClassPolicy.load(className) to null
            else -> throw IllegalArgumentException("Name an object or a class to read the field of")
        }
        val field = owner.fields.firstOrNull { it.name == name && (target != null || java.lang.reflect.Modifier.isStatic(it.modifiers)) }
            ?: throw IllegalArgumentException("$owner has no public field called \"$name\"")
        return try {
            field.isAccessible = true
            out(field.get(target))
        } catch (e: IllegalAccessException) {
            throw IllegalArgumentException("The field \"$name\" is not accessible")
        }
    }

    /** Forgets the object behind [handle]. Returns false when there was none, or it is the app. */
    fun release(handle: Int): Boolean = handle != ROOT && objects.remove(handle) != null

    /** Forgets every object but the app itself. */
    fun releaseAll() = objects.clear()

    private fun objectAt(handle: Int): Any =
        peek(handle) ?: throw IllegalArgumentException("Handle $handle is no longer valid; make the object again")

    private fun peek(handle: Int): Any? = if (handle == ROOT) root else objects[handle]

    private fun call(type: Class<*>, target: Any?, method: String, args: List<Any?>): Any? {
        val candidates = type.methods.filter { it.name == method && (target == null) == java.lang.reflect.Modifier.isStatic(it.modifiers) }
        val (chosen, values) = pick(candidates, args, { it.parameterTypes }, "${type.simpleName}.$method")
        return invokeMember(chosen, target, values)
    }

    /**
     * The member of [candidates] whose parameters take [args] best, with the
     * arguments in the types it wants. An argument that fits as it is counts
     * for more than one that had to be converted.
     */
    private fun <T> pick(candidates: List<T>, args: List<Any?>, parameters: (T) -> Array<Class<*>>, what: String): Pair<T, Array<Any?>> {
        var best: Pair<T, Array<Any?>>? = null
        var bestScore = -1
        for (candidate in candidates) {
            val types = parameters(candidate)
            if (types.size != args.size) continue
            val values = arrayOfNulls<Any>(types.size)
            var score = 0
            var fits = true
            for (index in types.indices) {
                val converted = coerce(args[index], types[index])
                if (converted === NO) {
                    fits = false
                    break
                }
                values[index] = converted
                score += fit(args[index], types[index])
            }
            if (fits && score > bestScore) {
                bestScore = score
                best = candidate to values
            }
        }
        return best ?: throw IllegalArgumentException(
            "None of $what takes these arguments: " + args.joinToString(prefix = "(", postfix = ")") { it?.javaClass?.simpleName ?: "null" },
        )
    }

    /** Calls a constructor or a method; what it threw comes back as the message. */
    /**
     * How well [arg] fits [type] as it is, 3 for exactly, 0 for not at all.
     * Settles between overloads that all take it: 7 is an int before a float,
     * and a String before an Object.
     */
    private fun fit(arg: Any?, type: Class<*>): Int {
        if (arg == null) return 0
        val primitive = primitive(type)
        if (primitive != null) {
            return when (arg) {
                is Int -> if (primitive == Int::class.javaPrimitiveType) 3 else if (primitive == Double::class.javaPrimitiveType || primitive == Float::class.javaPrimitiveType) 0 else 2
                is Long -> if (primitive == Long::class.javaPrimitiveType) 3 else if (primitive == Double::class.javaPrimitiveType || primitive == Float::class.javaPrimitiveType) 0 else 2
                is Double -> if (primitive == Double::class.javaPrimitiveType) 3 else if (primitive == Float::class.javaPrimitiveType) 2 else 1
                else -> 2
            }
        }
        return when {
            arg.javaClass == type -> 3
            type.isInstance(arg) && type != Any::class.java -> 2
            else -> 1
        }
    }

    private fun invokeMember(member: Executable, target: Any?, values: Array<Any?>): Any? = try {
        member.isAccessible = true
        when (member) {
            is Constructor<*> -> member.newInstance(*values)
            is Method -> member.invoke(target, *values)
            // Both kinds there are are above.
            else -> throw IllegalStateException("Unknown kind of member: $member")
        }
    } catch (e: InvocationTargetException) {
        throw IllegalArgumentException("${e.targetException.javaClass.simpleName}: ${e.targetException.message}")
    } catch (e: IllegalAccessException) {
        throw IllegalArgumentException("${member.name} is not accessible")
    }

    private object NO

    /** [arg] as [type] wants it, or [NO] when it cannot be. */
    private fun coerce(arg: Any?, type: Class<*>): Any? {
        if (arg == null) return if (type.isPrimitive) NO else null
        val primitive = primitive(type)
        if (primitive != null) return asPrimitive(arg, primitive) ?: NO
        val plain = type.isInstance(arg) || type == Any::class.java
        return when (arg) {
            // {"handle": 3} is the object kept here under that number.
            is Map<*, *> -> if (arg.size == 1 && arg["handle"] is Number) {
                peek((arg["handle"] as Number).toInt())?.takeIf { type.isInstance(it) } ?: NO
            } else {
                arg.takeIf { plain } ?: NO
            }
            is String -> when {
                plain -> arg
                type.isEnum -> type.enumConstants?.firstOrNull { (it as Enum<*>).name.equals(arg, ignoreCase = true) } ?: NO
                // android.net.Uri is named, not linked: the JVM tests have only Android's stubs.
                type.name == "android.net.Uri" -> runCatching { type.getMethod("parse", String::class.java).invoke(null, arg) }.getOrNull() ?: NO
                else -> NO
            }
            is List<*> -> if (type.isArray) {
                val of = type.componentType!!
                java.lang.reflect.Array.newInstance(of, arg.size).also { array ->
                    for (index in arg.indices) {
                        val element = coerce(arg[index], of)
                        if (element === NO) return NO
                        java.lang.reflect.Array.set(array, index, element)
                    }
                }
            } else {
                arg.takeIf { plain } ?: NO
            }
            else -> arg.takeIf { plain } ?: NO
        }
    }

    private fun asPrimitive(arg: Any, type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> arg as? Boolean
        Char::class.javaPrimitiveType -> (arg as? String)?.takeIf { it.length == 1 }?.get(0)
        else -> {
            val number = arg as? Number ?: return null
            val whole = number.toLong()
            val integral = number is Long || number is Int || (number is Double && number == Math.rint(number) && number.isFinite())
            when (type) {
                Int::class.javaPrimitiveType -> if (integral && whole in Int.MIN_VALUE..Int.MAX_VALUE) whole.toInt() else null
                Long::class.javaPrimitiveType -> if (integral) whole else null
                Short::class.javaPrimitiveType -> if (integral && whole in Short.MIN_VALUE..Short.MAX_VALUE) whole.toShort() else null
                Byte::class.javaPrimitiveType -> if (integral && whole in Byte.MIN_VALUE..Byte.MAX_VALUE) whole.toByte() else null
                Float::class.javaPrimitiveType -> number.toFloat()
                Double::class.javaPrimitiveType -> number.toDouble()
                else -> null
            }
        }
    }

    /** The primitive behind a wrapper such as `Integer`; itself for a primitive; null for any other type. */
    private fun primitive(type: Class<*>): Class<*>? = when (type) {
        Int::class.javaObjectType -> Int::class.javaPrimitiveType
        Long::class.javaObjectType -> Long::class.javaPrimitiveType
        Short::class.javaObjectType -> Short::class.javaPrimitiveType
        Byte::class.javaObjectType -> Byte::class.javaPrimitiveType
        Float::class.javaObjectType -> Float::class.javaPrimitiveType
        Double::class.javaObjectType -> Double::class.javaPrimitiveType
        Boolean::class.javaObjectType -> Boolean::class.javaPrimitiveType
        Char::class.javaObjectType -> Char::class.javaPrimitiveType
        else -> type.takeIf { it.isPrimitive }
    }

    /** What goes back to the script: plain data as it is, anything else kept here and named by a handle. */
    private fun out(value: Any?, depth: Int = 0): Any? = try {
        plain(value, depth)
    } catch (e: IllegalArgumentException) {
        throw e
    } catch (e: Exception) {
        // Something on the way to a plain form failed; the object itself is still there to call on.
        keep(value!!)
    }

    private fun plain(value: Any?, depth: Int): Any? = when (value) {
        null -> null
        is String, is Boolean -> value
        is Char -> value.toString()
        is Float -> value.toDouble().takeIf { it.isFinite() }
        is Double -> value.takeIf { it.isFinite() }
        is Number -> value.toLong().takeIf { it.toString() == value.toString() } ?: value.toString()
        is Class<*> -> value.name
        is Enum<*> -> value.name
        is Array<*> -> value.map { out(it, depth + 1) }
        is Iterable<*> -> value.map { out(it, depth + 1) }
        is Map<*, *> -> value.entries.associate { (key, entry) -> key.toString() to out(entry, depth + 1) }
        // Anything else: its public fields one level deep, and a handle to go on with.
        else -> {
            ClassPolicy.check(value)
            val handle = keep(value)
            if (depth >= MAX_DEPTH) return handle
            val fields = LinkedHashMap<String, Any?>()
            for (field in value.javaClass.fields) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers) || fields.size == MAX_FIELDS) continue
                fields[field.name] = out(runCatching { field.isAccessible = true; field.get(value) }.getOrNull(), depth + 1)
            }
            if (fields.isEmpty()) handle else fields + handle
        }
    }

    private fun keep(value: Any): Map<String, Any?> {
        val id = nextHandle++
        objects[id] = value
        return mapOf("handle" to id, "class" to value.javaClass.simpleName)
    }

    companion object {
        /** The app itself. */
        const val ROOT = 0
        private const val MAX_HANDLES = 64
        private const val MAX_FIELDS = 40
        private const val MAX_DEPTH = 3
    }
}
