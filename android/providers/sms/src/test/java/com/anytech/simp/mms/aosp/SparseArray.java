package com.anytech.simp.mms.aosp;

import java.util.HashMap;

/** Test-only stand-in for android.util.SparseArray, whose JVM unit-test stub stores nothing. */
final class SparseArray<E> {
    private final HashMap<Integer, E> values = new HashMap<>();
    void put(int key, E value) { values.put(key, value); }
    E get(int key) { return values.get(key); }
    E get(int key, E fallback) { return values.containsKey(key) ? values.get(key) : fallback; }
}
