package com.jefferyforbes.flowdebugger.inspector

import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException

/**
 * Bounded reflection lookup cache for Compose semantics and view inspection.
 */
internal object ReflectionMemberCache {

    private const val MAX_CACHE_SIZE = 512
    private val NO_METHOD_SENTINEL = Any()
    private val NO_FIELD_SENTINEL = Any()

    private val methodCache = ConcurrentHashMap<String, Any>()
    private val fieldCache = ConcurrentHashMap<String, Any>()
    private val composeClassCache = ConcurrentHashMap<Class<*>, Boolean>()

    fun isComposeView(clazz: Class<*>): Boolean {
        composeClassCache[clazz]?.let { return it }
        val isCompose = checkHierarchyForCompose(clazz)
        if (composeClassCache.size >= MAX_CACHE_SIZE) {
            composeClassCache.clear()
        }
        composeClassCache[clazz] = isCompose
        return isCompose
    }

    private fun checkHierarchyForCompose(clazz: Class<*>): Boolean {
        var curr: Class<*>? = clazz
        while (curr != null && curr != Any::class.java) {
            if (curr.name.contains("Compose")) return true
            curr = curr.superclass
        }
        return false
    }

    fun clear() {
        methodCache.clear()
        fieldCache.clear()
        composeClassCache.clear()
    }

    fun invokeNoArg(target: Any, methodName: String): Any? {
        return try {
            val method = getCachedMethod(target.javaClass, methodName) ?: return null
            method.invoke(target)
        } catch (e: InvocationTargetException) {
            when (val cause = e.cause) {
                is CancellationException -> throw cause
                is VirtualMachineError -> throw cause
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    fun readFloatProperty(target: Any, getterName: String, fieldName: String): Float {
        (invokeNoArg(target, getterName) as? Number)?.let { return it.toFloat() }
        return try {
            val field = findFieldInHierarchy(target.javaClass, fieldName)
            (field?.get(target) as? Number)?.toFloat() ?: 0f
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            0f
        }
    }

    fun findFieldInHierarchy(clazz: Class<*>?, fieldName: String): Field? {
        return getCachedField(clazz, fieldName)
    }

    private fun getCachedMethod(clazz: Class<*>, methodName: String): Method? {
        val key = "${clazz.name}#$methodName"
        val existing = methodCache[key]
        if (existing != null) {
            return existing as? Method
        }
        val found = try {
            findZeroArgMethod(clazz, methodName)?.also { it.isAccessible = true }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            null
        }
        storeInBoundedCache(methodCache, key, found ?: NO_METHOD_SENTINEL)
        return found
    }

    private fun findZeroArgMethod(clazz: Class<*>, methodName: String): Method? {
        try {
            findMatchingZeroArgMethod(clazz.methods, methodName)?.let { return it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            // Ignore NoClassDefFoundError / LinkageError / SecurityException on clazz.methods
        }
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            try {
                findMatchingZeroArgMethod(current.declaredMethods, methodName)?.let { return it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: VirtualMachineError) {
                throw e
            } catch (_: Throwable) {
                // Ignore NoClassDefFoundError / LinkageError / SecurityException on declaredMethods
            }
            current = current.superclass
        }
        return null
    }

    private fun findMatchingZeroArgMethod(methods: Array<Method>, methodName: String): Method? {
        for (method in methods) {
            if (method.name == methodName && method.parameterTypes.isEmpty()) return method
        }
        return null
    }

    private fun getCachedField(clazz: Class<*>?, fieldName: String): Field? {
        if (clazz == null || clazz == Any::class.java) return null
        val key = "${clazz.name}#$fieldName"
        val existing = fieldCache[key]
        if (existing != null) {
            return existing as? Field
        }
        val match = try {
            findDeclaredFieldInHierarchy(clazz, fieldName)?.also { it.isAccessible = true }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            null
        }
        storeInBoundedCache(fieldCache, key, match ?: NO_FIELD_SENTINEL)
        return match
    }

    private fun storeInBoundedCache(cache: ConcurrentHashMap<String, Any>, key: String, value: Any) {
        if (cache.size >= MAX_CACHE_SIZE) {
            cache.clear()
        }
        cache[key] = value
    }

    private fun findDeclaredFieldInHierarchy(clazz: Class<*>, fieldName: String): Field? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            try {
                return current.getDeclaredField(fieldName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: VirtualMachineError) {
                throw e
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            } catch (_: Throwable) {
                current = current.superclass
            }
        }
        return null
    }
}
