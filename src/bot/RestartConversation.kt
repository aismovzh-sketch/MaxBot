package bot

/** A user-visible dialog error that returns the conversation to its first step. */
class RestartConversation(message: String) : RuntimeException(message)
