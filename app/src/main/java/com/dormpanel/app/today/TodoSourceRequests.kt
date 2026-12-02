package com.dormpanel.app.today

/** Main-thread ownership of a source read and its resulting picker. */
internal class TodoSourceRequests {
    class Request(val owner: Any, val editorIsCurrent: () -> Boolean) {
        var dismissPicker: (() -> Unit)? = null
    }

    private var current: Request? = null

    fun start(owner: Any, editorIsCurrent: () -> Boolean): Request {
        cancel()
        return Request(owner, editorIsCurrent).also { current = it }
    }

    fun present(request: Request, show: () -> (() -> Unit)) {
        if (isCurrent(request) && request.dismissPicker == null) request.dismissPicker = show()
    }

    fun select(request: Request, applyChoice: () -> Unit) {
        if (request.dismissPicker == null || !isCurrent(request)) return
        dismissed(request)
        applyChoice()
    }

    fun dismissed(request: Request) {
        if (current === request) current = null
        request.dismissPicker = null
    }

    fun cancel(owner: Any? = null) {
        val request = current ?: return
        if (owner != null && request.owner !== owner) return
        val dismiss = request.dismissPicker
        dismissed(request)
        dismiss?.invoke()
    }

    private fun isCurrent(request: Request) = current === request && request.editorIsCurrent()
}
