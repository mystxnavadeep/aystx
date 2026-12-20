package com.aystx.com.skydive

/** Common session interface for both ChatGPT Pro (SkydivePeer) and Sarvam GLM-5.3 Flash (SarvamAgentPeer). */
internal interface SessionPeer : AutoCloseable {
    fun start()
    fun resize(next: Pair<Int, Int>)
    fun interrupt()
}
