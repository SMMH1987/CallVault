/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

/**
 * JNI bindings of tinyasr (libtinyasr_jni.so, see app/src/main/cpp/tinyasr_jni.c). Whole-file API only.
 * Every call for one models handle must come from the same thread: [TinyAsrEngine] guarantees it.
 */
internal object TinyAsrNative {
    /** False when the build has no engine (BuildConfig.TINYASR) or the library failed to load. */
    val loaded: Boolean by lazy {
        runCatching { System.loadLibrary("tinyasr_jni") }.isSuccess
    }

    external fun version(): Int
    /** Pins the calling thread to the fast cores; 0 on failure. */
    external fun load(modelPath: String, vadPath: String, maxThreads: Int): Long
    external fun free(models: Long)
    external fun langCount(models: Long): Int
    external fun lang(models: Long, index: Int): String?
    external fun fileNew(models: Long, pcm: FloatArray, langs: String?, beam: Int): Long
    /** Next piece of final words, JSON array of {"text","start","end"} (seconds), or null at the end. */
    external fun fileNext(file: Long): String?
    external fun fileProgress(file: Long): Float
    external fun fileFree(file: Long)
}
