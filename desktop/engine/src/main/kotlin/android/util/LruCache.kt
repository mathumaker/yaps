package android.util

/** Size-bounded access-ordered cache with Android's overridable hooks. */
open class LruCache<K : Any, V : Any>(private var maxSize: Int) {
    private val map = LinkedHashMap<K, V>(16, 0.75f, true)
    private var size = 0

    @Synchronized fun get(key: K): V? = map[key] ?: create(key)?.also { put(key, it) }

    fun put(key: K, value: V): V? {
        val previous: V?
        synchronized(this) {
            size += safeSizeOf(key, value)
            previous = map.put(key, value)
            if (previous != null) size -= safeSizeOf(key, previous)
        }
        if (previous != null) entryRemoved(false, key, previous, value)
        trimToSize(maxSize)
        return previous
    }

    fun remove(key: K): V? {
        val previous: V?
        synchronized(this) {
            previous = map.remove(key)
            if (previous != null) size -= safeSizeOf(key, previous)
        }
        if (previous != null) entryRemoved(false, key, previous, null)
        return previous
    }

    fun trimToSize(maxSize: Int) {
        while (true) {
            val evicted: Map.Entry<K, V>
            synchronized(this) {
                if (size <= maxSize || map.isEmpty()) return
                evicted = map.entries.first()
                map.remove(evicted.key)
                size -= safeSizeOf(evicted.key, evicted.value)
            }
            entryRemoved(true, evicted.key, evicted.value, null)
        }
    }

    fun evictAll() = trimToSize(-1)
    @Synchronized fun size(): Int = size
    @Synchronized fun maxSize(): Int = maxSize
    @Synchronized fun snapshot(): Map<K, V> = LinkedHashMap(map)
    fun resize(maxSize: Int) { synchronized(this) { this.maxSize = maxSize }; trimToSize(maxSize) }

    protected open fun entryRemoved(evicted: Boolean, key: K, oldValue: V, newValue: V?) {}
    protected open fun create(key: K): V? = null
    protected open fun sizeOf(key: K, value: V): Int = 1

    private fun safeSizeOf(key: K, value: V): Int = sizeOf(key, value).also { check(it >= 0) { "Negative size" } }
}
