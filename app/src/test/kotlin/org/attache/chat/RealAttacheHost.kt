/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.attache.chat

import java.io.File

/**
 * A real attache-host for the tests that run one. The app carries none any
 * more (the phone works only beside the TUI): the one named by
 * ATTACHE_HOST_BIN, else the desktop repository's macOS build beside this
 * one (`host/build-all.sh`), else the one installed on this Mac.
 */
object RealAttacheHost {
    val file: File? by lazy {
        val arch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x86_64"
        listOfNotNull(
            System.getenv("ATTACHE_HOST_BIN"),
            "../../Attache/host/dist/darwin-$arch/attache-host",
            System.getProperty("user.home") + "/.local/bin/attache-host",
        ).map { File(it).absoluteFile }.firstOrNull { it.canExecute() }
    }
}
