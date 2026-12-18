package com.homecore.smarthome.platform

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.okhttp.OkHttp

actual fun httpEngineFactory(): HttpClientEngineFactory<*> = OkHttp

actual fun currentTimeMillis(): Long = System.currentTimeMillis()
