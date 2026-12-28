package com.doublesymmetry.trackplayer.module

import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactMethod
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Every promise method of the module returns void. Under the new architecture the TurboModule
 * bridge refuses a promise method that returns a value: a `fun x(..., callback: Promise) =
 * scope.launch { }` returns a Job, and every call of it fails in JS with no error code. Commit
 * 9694e71b fixed them all but updateMetadataForTrack, which Djeeloo's phone proof found on
 * 2026-12-28 (renaming a song failed on Android only).
 */
class MusicModuleReactMethodsTest {
    @Test
    fun everyPromiseMethodReturnsVoid() {
        val wrong = MusicModule::class.java.declaredMethods
            .filter { it.isAnnotationPresent(ReactMethod::class.java) }
            .filter { method -> method.parameterTypes.any { Promise::class.java.isAssignableFrom(it) } }
            .filter { it.returnType != Void.TYPE }
            .map { it.name }
            .sorted()
        assertEquals(emptyList<String>(), wrong)
    }
}
