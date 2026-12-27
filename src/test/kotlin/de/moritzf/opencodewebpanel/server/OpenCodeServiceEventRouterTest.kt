package de.moritzf.opencodewebpanel.server

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class OpenCodeServiceEventRouterTest {
    @Test
    fun aFormerAliasCannotDeliverEventsToThePreviousLocation() {
        val root = Files.createTempDirectory("ocwp-event-alias").toRealPath()
        try {
            val first = Files.createDirectory(root.resolve("first"))
            val second = Files.createDirectory(root.resolve("second"))
            val link = root.resolve("current")
            assumeTrue(runCatching { Files.createSymbolicLink(link, first) }.isSuccess)
            val received = mutableListOf<String>()
            val listener =
                object : OpenCodeGlobalEventListener {
                    override fun eventReceived(event: OpenCodeGlobalEvent) {
                        received += event.backendId
                    }
                }
            val router =
                OpenCodeServiceEventRouter(
                    {
                        mapOf(
                            OpenCodeServerProtocol.filesystemPathKey(first.toString())!! to "first",
                        )
                    },
                    { link.toString() },
                    { listener },
                )
            val selected = link.toString()
            assertTrue(
                OpenCodeHostPaths.sameServerDirectory("native:fixture", selected, first.toString()),
            )
            assertFalse(
                OpenCodeHostPaths.sameServerDirectory(
                    "service:fixture",
                    selected,
                    first.toString(),
                ),
            )
            Files.delete(link)
            Files.createSymbolicLink(link, second)
            assertFalse(
                OpenCodeHostPaths.sameServerDirectory("native:fixture", selected, first.toString()),
            )
            assertFalse(
                OpenCodeHostPaths.sameServerDirectory(
                    "service:fixture",
                    selected,
                    second.toString(),
                ),
            )
            val event =
                checkNotNull(
                    OpenCodeGlobalEventStream.parseCliEvent(
                        """{"id":"evt_1","type":"session.status","data":{"sessionID":"ses_1"}}""",
                        null,
                        router::resolveLocation,
                    ),
                )
            router.eventReceived(event)
            router.eventReceived(event.copy(directory = first.toString()))
            assertEquals(listOf("first"), received)
        } finally {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
            }
        }
    }

    @Test
    fun routesOnlyToTheExactDirectoryIncludingTrailingWhitespace() {
        val received = mutableListOf<String>()
        val listener =
            object : OpenCodeGlobalEventListener {
                override fun eventReceived(event: OpenCodeGlobalEvent) {
                    received.add(event.backendId)
                }
            }
        val router =
            OpenCodeServiceEventRouter(
                { mapOf("/example/work" to "a", "/example/work " to "b") },
                { "/example/work " },
                { listener },
            )
        val event =
            checkNotNull(
                OpenCodeGlobalEventStream.parseCliEvent(
                    """{"id":"evt_1","type":"session.status","data":{"sessionID":"ses_1"}}""",
                    null,
                    router::resolveLocation,
                ),
            )
        router.eventReceived(event)
        router.eventReceived(event.copy(directory = "/example/work"))
        if (!com.intellij.openapi.util.SystemInfo.isWindows)
            router.eventReceived(event.copy(directory = "/example\\work"))
        assertEquals(listOf("b", "a"), received)
    }

    @Test
    fun movedAndDeletedSessionsInvalidateOpenPanelsWithoutPublishingForeignEvents() {
        val invalidated = mutableListOf<String>()
        val listener =
            object : OpenCodeGlobalEventListener {
                override fun sessionInvalidated(backendId: String, sessionID: String) {
                    invalidated.add("$backendId:$sessionID")
                }

                override fun eventReceived(event: OpenCodeGlobalEvent) =
                    error("Unexpected foreign event")
            }
        val router =
            OpenCodeServiceEventRouter(
                { mapOf("/one" to "a", "/two" to "b") },
                { null },
                { listener },
            )
        router.eventReceived(
            checkNotNull(
                OpenCodeGlobalEventStream.parseCliEvent(
                    """{"id":"evt_move","type":"session.moved","data":{"sessionID":"ses_1","location":{"directory":"/outside"}}}""",
                    null,
                ),
            ),
        )
        for (type in listOf("session.deleted", "session.moved")) {
            OpenCodeGlobalEventStream.parseCliEvent(
                    """{"id":"evt_2","type":"$type","data":{"sessionID":"ses_2"}}""",
                    null,
                    router::resolveLocation,
                )
                ?.let(router::eventReceived)
        }
        assertEquals(
            listOf("a:ses_1", "b:ses_1", "a:ses_2", "b:ses_2", "a:ses_2", "b:ses_2"),
            invalidated,
        )
    }

    @Test
    fun archivingAndRestoringInvalidateVisibleSessionsEvenWithoutALocationOrCachedOwner() {
        val received = mutableListOf<String>()
        val listener =
            object : OpenCodeGlobalEventListener {
                override fun sessionInvalidated(backendId: String, sessionID: String) {
                    received.add("invalidate:$backendId:$sessionID")
                }

                override fun eventReceived(event: OpenCodeGlobalEvent) {
                    received.add("${event.type}:${event.backendId}")
                }
            }
        val router =
            OpenCodeServiceEventRouter(
                { mapOf("/one" to "a", "/two" to "b") },
                { error("Invalidation must not depend on a session lookup") },
                { listener },
            )
        fun emit(type: String, extra: String = "") {
            OpenCodeGlobalEventStream.parseCliEvent(
                    """{"id":"evt_a","type":"$type","data":{"sessionID":"ses_1"}$extra}""",
                    null,
                    router::resolveLocation,
                ) {
                    router.sessionInvalidated("service", it)
                }
                ?.let(router::eventReceived)
        }
        emit("session.created", ""","location":{"directory":"/one"}""")
        emit("session.archived")
        emit("session.unarchived")
        emit("session.archived", ""","location":null""")
        emit("session.unarchived", ""","location":{"directory":"/other"}""")
        val invalidate = listOf("invalidate:a:ses_1", "invalidate:b:ses_1")
        assertEquals(
            listOf("session.created:a") +
                invalidate +
                "session.archived:a" +
                invalidate +
                invalidate +
                invalidate,
            received,
        )
    }

    @Test
    fun malformedMovesAndDeletionsRetireTheCachedOwnerWithoutRoutingToEitherProject() {
        var current = "/one"
        val received = mutableListOf<String>()
        val listener =
            object : OpenCodeGlobalEventListener {
                override fun sessionInvalidated(backendId: String, sessionID: String) {
                    received.add("invalidate:$backendId:$sessionID")
                }

                override fun eventReceived(event: OpenCodeGlobalEvent) {
                    received.add("${event.type}:${event.backendId}")
                }
            }
        val router =
            OpenCodeServiceEventRouter(
                { mapOf("/one" to "a", "/two" to "b") },
                { current },
                { listener },
            )
        fun emit(type: String, location: String = "") {
            OpenCodeGlobalEventStream.parseCliEvent(
                    """{"id":"evt_1","type":"$type","data":{"sessionID":"ses_1"}$location}""",
                    null,
                    router::resolveLocation,
                ) {
                    router.sessionInvalidated("service", it)
                }
                ?.let(router::eventReceived)
        }
        emit("session.execution.started")
        current = "/two"
        emit("session.moved", ""","location":null""")
        emit("session.execution.started")
        current = "/one"
        emit("session.deleted", ""","location":{"directory":"."}""")
        emit("session.execution.succeeded")
        assertEquals(
            listOf(
                "session.status:a",
                "invalidate:a:ses_1",
                "invalidate:b:ses_1",
                "session.status:b",
                "invalidate:a:ses_1",
                "invalidate:b:ses_1",
                "session.status:a",
            ),
            received,
        )
    }

    @Test
    fun locatedFormCachesItsSessionForLaterUnlocatedEvents() {
        val received = mutableListOf<String>()
        var lookups = 0
        val listener =
            object : OpenCodeGlobalEventListener {
                override fun eventReceived(event: OpenCodeGlobalEvent) {
                    received.add("${event.type}:${event.backendId}")
                }
            }
        val router =
            OpenCodeServiceEventRouter(
                { mapOf("/example" to "a") },
                {
                    lookups++
                    "/example"
                },
                { listener },
            )
        fun emit(type: String, data: String, location: Boolean = false) {
            val locationJson = if (location) ""","location":{"directory":"/example"}""" else ""
            OpenCodeGlobalEventStream.parseCliEvent(
                    """{"id":"evt_1","type":"$type"$locationJson,"data":$data}""",
                    null,
                    router::resolveLocation,
                )
                ?.let(router::eventReceived)
        }
        router.connected("service")
        emit("form.created", """{"form":{"id":"frm_1","sessionID":"ses_1"}}""", location = true)
        emit("session.execution.started", """{"sessionID":"ses_1"}""")
        assertEquals(0, lookups)
        assertEquals(listOf("question.asked:a", "session.status:a"), received)
    }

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
                "question.asked:b",
                "session.moved:b",
                "session.status:a",
                "connected:b",
                "session.status:b",
            ),
            received,
        )
    }
}
