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

package org.connectbot

import android.app.Application
import android.content.Context
import dagger.hilt.android.HiltAndroidApp
import org.connectbot.logging.TimberInitializer
import org.connectbot.util.SplitCompatLoader
import javax.inject.Inject

@HiltAndroidApp
class ConnectBotApplication : Application() {

    @Inject
    lateinit var timberInitializer: TimberInitializer

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        SplitCompatLoader.install(this)
    }

    override fun onCreate() {
        super.onCreate()
        timberInitializer.initialize()
        timber.log.Timber.plant(org.attache.link.AppLogTree())
        org.attache.link.Diagnostics.load(this)
        org.attache.link.AppLog.start(this)
        org.attache.link.StateParts.put("app") { org.attache.link.DeviceLinks.deviceInfo(this).app }
        org.attache.link.StateParts.put("device") { "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}" }
        org.attache.link.StateParts.put("log") {
            org.json.JSONObject()
                .put("buffered", org.attache.link.AppLog.app.size())
                .put("latest", org.attache.link.AppLog.app.latest.value)
                .put("logcat", org.attache.link.AppLog.logcatStatus)
                .put("sending", org.attache.link.Diagnostics.enabled.value)
        }
        org.attache.link.StateParts.put("screen") { org.attache.link.shownScreen }
        val startedAt = System.currentTimeMillis()
        org.attache.link.StateParts.put("uptime_s") { (System.currentTimeMillis() - startedAt) / 1000 }
    }
}
