package app.livesub

/**
 * 只有语气词的一段译文：“嗯”“呃”，或者带逗号、句号的“那个，”。
 * Gemini 逐段直译时会把这些单独翻出来，只会让字幕更碎。
 * 不带标点的“那个”“这个”可能是半句话（后面接“问题”），不算；单独的标点也不算。
 */
object Filler {
    private val REGEX = Regex("^\\s*(?:(?:嗯+|呃+|额+|唔+)[\\s，,。.…~～]*|(?:那个|这个)\\s*[，,。.…]+\\s*)$")

    fun matches(text: String): Boolean = REGEX.matches(text)
}
