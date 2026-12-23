package com.dkapp.data.repo

import android.system.OsConstants
import android.util.Log
import java.io.File

internal object AtomicNoReplaceNative {
    private const val TAG = "DKAppAtomicRename"

    private val loaded: Boolean by lazy {
        try {
            System.loadLibrary("dkapp_atomic_rename_jni")
            true
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "loadLibrary failed: ${e.message}")
            false
        } catch (e: SecurityException) {
            Log.e(TAG, "loadLibrary denied: ${e.message}")
            false
        }
    }

    private external fun nativeRenameNoReplace(src: ByteArray, dst: ByteArray): Int

    fun publish(src: File, dst: File): Boolean {
        if (!loaded) return false
        val err = try {
            nativeRenameNoReplace(src.path.toByteArray(Charsets.UTF_8), dst.path.toByteArray(Charsets.UTF_8))
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "nativeRenameNoReplace unavailable: ${e.message}")
            return false
        }
        if (err == 0) return true
        Log.w(TAG, "renameat2(RENAME_NOREPLACE) failed: errno=$err (${OsConstants.errnoName(err)})")
        return false
    }
}
