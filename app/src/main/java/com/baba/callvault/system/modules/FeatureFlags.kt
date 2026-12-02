/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.modules

import com.baba.callvault.BuildConfig
import com.baba.callvault.system.remoteconfig.RemoteConfig

/** The build edition, from the Gradle product flavor. */
enum class Edition { FULL, DEMO;
    companion object {
        fun of(name: String): Edition = if (name.equals("demo", ignoreCase = true)) DEMO else FULL
        val current: Edition get() = of(BuildConfig.EDITION)
    }
}

/**
 * One answer to "is this module on?". Rule: the edition must allow the module, then the signed
 * remote config may switch it (features.<key>), else the module default applies.
 */
object FeatureFlags {
    fun isEnabled(
        module: AppModule,
        edition: Edition = Edition.current,
        remote: (String) -> Boolean? = { key -> RemoteConfig.state.value?.let { c -> if (c.features.has(key)) c.features.optBoolean(key) else null } }
    ): Boolean {
        if (edition == Edition.DEMO && !module.demo) return false
        return remote(module.key) ?: module.defaultOn
    }

    fun enabledModules(edition: Edition = Edition.current, remote: (String) -> Boolean? = { null }): Set<AppModule> =
        AppModule.entries.filter { isEnabled(it, edition, remote) }.toSet()
}
