// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

// AOSP masks: rates 1/2 = 44.1/48 kHz; depth 1 = 16 bit; channel 2 = stereo.
internal val aac44State = CodecState(CodecId.Legacy(1), 1, 1, 2)
internal val aac48State = CodecState(CodecId.Legacy(1), 2, 1, 2)
internal val aac48Request = CodecRequest(CodecId.Legacy(1), 2, 1, 2)
internal val aacCapabilities = listOf(CodecCapability(CodecId.Legacy(1), 3, 1, 2))

internal class FakeDevice(var actual: CodecState? = aac44State) : RestoreEngine.Host {
    var isConnected = true
    var isAssociated = true
    var capabilities = aacCapabilities
    val writes = mutableListOf<CodecRequest>()

    override fun connected() = isConnected
    override fun associated() = isAssociated
    override fun snapshot() = RestoreEngine.Ready(actual, capabilities)
    override fun read() = actual
    // No cached report: every read already reflects the last write.
    override fun readBack() = read()
    override fun write(request: CodecRequest): CodecRequest {
        writes += request
        return request
    }
}
