package com.homecore.smarthome.platform

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.darwin.Darwin
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970

actual fun httpEngineFactory(): HttpClientEngineFactory<*> = Darwin

actual fun currentTimeMillis(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()

/** iOS needs getifaddrs via cinterop; the scanner falls back to the subnets of configured integrations. */
actual fun localIpv4(): String? = null
