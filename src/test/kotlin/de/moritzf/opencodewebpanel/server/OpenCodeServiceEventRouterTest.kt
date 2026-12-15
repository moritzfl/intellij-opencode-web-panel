package de.moritzf.opencodewebpanel.server

import org.junit.Assert.assertEquals
import org.junit.Test

class OpenCodeServiceEventRouterTest {
    @Test
    fun unlocatedTurnsAndFormsFollowSessionsAcrossMoveReconnectAndDetach() {
        val targets = mutableMapOf("/example" to "a", "/example/nested" to "b")
        val received = mutableListOf<String>()
        var directory = "/example/nested"
        var lookups = 0
        val listener =
            object : OpenCodeGlobalEventListener {
                override fun connected(backendId: String) {
                    received.add("connected:$backendId")
                }

                override fun eventReceived(event: OpenCodeGlobalEvent) {
                    received.add("${event.type}:${event.backendId}")
                }
            }
        val router =
            OpenCodeServiceEventRouter(
                { targets },
                {
                    lookups++
                    if (it == "ses_1") directory else null
                },
                { listener },
            )
        fun emit(type: String, data: String = """{"sessionID":"ses_1"}""") {
            OpenCodeGlobalEventStream.parseCliEvent(
                    """{"id":"evt_1","type":"$type","data":$data}""",
                    null,
                    router::resolveLocation,
                )
                ?.let(router::eventReceived)
        }
        router.connected("service")
        emit("session.execution.started")
        emit("form.created", """{"form":{"sessionID":"ses_1"}}""")
        emit("message.part.delta", """{"sessionID":"ses_2"}""")
        assertEquals(1, lookups)
        directory = "/example"
        emit("session.moved")
        emit("session.execution.succeeded")
        targets.remove(directory)
        emit("permission.asked")
        directory = "/example/nested"
        router.connected("service")
        emit("session.execution.started")
        emit("session.error", """{"sessionID":"ses_unknown"}""")
        emit("permission.asked", """{"directory":"/elsewhere","sessionID":"ses_1"}""")
        assertEquals(
            listOf(
                "connected:a",
                "connected:b",
                "session.status:b",
                "form.created:b",
                "session.moved:b",
                "session.status:a",
                "connected:b",
                "session.status:b",
            ),
            received,
        )
    }
}
