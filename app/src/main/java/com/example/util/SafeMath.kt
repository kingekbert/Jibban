package com.example.util

/**
 * Overflow-safe saturating Long arithmetic helpers for financial aggregation and UI math.
 */
object SafeMath {

    fun safeAdd(a: Long, b: Long): Long {
        val result = a + b
        if (((a xor result) and (b xor result)) < 0L) {
            return if (a >= 0L) Long.MAX_VALUE else Long.MIN_VALUE
        }
        return result
    }

    fun safeSubtract(a: Long, b: Long): Long {
        val result = a - b
        if (((a xor b) and (a xor result)) < 0L) {
            return if (a >= 0L) Long.MAX_VALUE else Long.MIN_VALUE
        }
        return result
    }

    fun safeAbs(value: Long): Long {
        return if (value == Long.MIN_VALUE) Long.MAX_VALUE else kotlin.math.abs(value)
    }

    inline fun <T> Iterable<T>.safeSumOf(selector: (T) -> Long): Long {
        var acc = 0L
        for (element in this) {
            acc = safeAdd(acc, selector(element))
        }
        return acc
    }
}
