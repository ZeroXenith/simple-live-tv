package com.simple.livetv

data class Channel(
    val name: String,
    val group: String,
    val urls: List<String>
)

data class SourcePreset(
    val id: String,
    val title: String,
    val urls: List<String>
)
