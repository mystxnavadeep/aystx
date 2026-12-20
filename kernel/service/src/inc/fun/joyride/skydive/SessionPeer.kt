package inc.`fun`.joyride.skydive

/** Common session interface for both ChatGPT Pro (SkydivePeer) and Gemini Live (GeminiLivePeer). */
internal interface SessionPeer : AutoCloseable {
    fun start()
    fun resize(next: Pair<Int, Int>)
    fun interrupt()
}
