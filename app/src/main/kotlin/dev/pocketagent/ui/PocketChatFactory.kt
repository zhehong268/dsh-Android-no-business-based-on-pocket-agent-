package dev.pocketagent.ui

import android.content.Context
import dev.pocketagent.android.PrefsKeyValueStore
import dev.pocketagent.android.SetupStores
import dev.pocketagent.chat.ChatController
import dev.pocketagent.chat.ChatStore
import dev.pocketagent.llm.HttpCaller
import dev.pocketagent.llm.OkHttpTransport
import dev.pocketagent.llm.Providers
import kotlinx.coroutines.CoroutineScope

internal fun createPocketChatController(context: Context, scope: CoroutineScope): ChatController {
    val app = context.applicationContext ?: context
    val repository = SetupStores.repository(app)
    val store = ChatStore(PrefsKeyValueStore(app.getSharedPreferences("dsh_chat", Context.MODE_PRIVATE)))
    return ChatController(
        scope = scope,
        client = {
            val config = repository.load() ?: throw IllegalArgumentException()
            Providers.create(config, HttpCaller(OkHttpTransport()))
        },
        store = store,
        contextTokens = { repository.load()?.contextTokens ?: 128_000 },
    )
}
