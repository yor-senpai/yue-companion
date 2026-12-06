package com.uacompanion.riko

data class ChatMessage(
    val id: String,
    val sender: Sender,
    val text: String,
    val time: String,
    val toolBadge: String? = null,
    val isError: Boolean = false
) {
    enum class Sender { USER, YUE, SYSTEM }
}

data class GalleryMediaItem(
    val id: String,
    val title: String,
    val type: String,
    val uriOrMeta: String,
    val subtitle: String
)
