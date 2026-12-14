package com.ouroboros.ring.floor

import android.content.Context
import com.ouroboros.ring.bigbrain.CaptureStore
import com.ouroboros.ring.bigbrain.CaptureSync
import com.ouroboros.ring.bigbrain.CaptureSyncWorker
import com.ouroboros.ring.bigbrain.ContractJson
import com.ouroboros.ring.bigbrain.DoorBody
import com.ouroboros.ring.bigbrain.DoorClient
import com.ouroboros.ring.bigbrain.DoorResult
import com.ouroboros.ring.bigbrain.DoorTool
import com.ouroboros.ring.bigbrain.FloorAction
import com.ouroboros.ring.bigbrain.FloorItem
import com.ouroboros.ring.bigbrain.McpClient
import com.ouroboros.ring.bigbrain.OpKind
import com.ouroboros.ring.bigbrain.OpState
import com.ouroboros.ring.bigbrain.OutboxOp
import com.ouroboros.ring.bigbrain.PassResult
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit

/** What the Floor tab shows: the items, when they came, and one line when the last refresh did not work. */
data class FloorView(
    val items: List<FloorItem>,
    /** When the door gave these items; null when Floor never loaded on this phone. */
    val fetchedAt: Instant?,
    /** True when the items are the cached ones (offline, refused, or not refreshed yet). */
    val fromCache: Boolean,
    val problem: String? = null,
) {
    val cards: List<FloorCard> get() = FloorModels.cards(items)
    val loaded: Boolean get() = fetchedAt != null
}

enum class PressState {
    /** Floor took it. */
    LANDED,
    /** The door filed it for the second agent (Start, Switch on). */
    WAITING,
    /** The door or Floor refused it, with their words. */
    REFUSED,
    /** In the outbox: the door could not be reached; it goes on a later pass. */
    QUEUED,
    /** The request left and no answer came back (D7): Retry or refresh. */
    UNCONFIRMED,
    /** Nothing sent: a note is missing. */
    ASK,
    /** In the outbox, but the door refused this phone or no door is built in. */
    STOPPED,
}

/** One tap press and, once it settled, the refreshed list. */
data class PressOutcome(
    val state: PressState,
    val line: String,
    val opId: String? = null,
    val view: FloorView? = null,
)

/**
 * Floor through the door (plan bigbrain-app, S7):
 *
 *  - [refresh]: floor_list through the door client (session phone:floor),
 *    cached in filesDir/capture/floor.json with its time. A refresh is a
 *    read, never an outbox op: offline it queues nothing and the cached list
 *    shows with its time.
 *  - [press]: a door op floor_act with the exact action and target the list
 *    offered, through the capture outbox, then one sync pass; the list
 *    refreshes once the press settled (taken or refused). The same press
 *    still in the outbox is never queued a second time.
 *
 * Plain JVM apart from [get]; tests pass a fake door and a pass.
 */
class FloorRepo(
    private val store: CaptureStore,
    private val door: DoorClient,
    /** One capture sync pass (the app's CaptureSync); null in a test that wants none. */
    private val pass: suspend () -> PassResult? = { null },
    private val clock: () -> Instant = { store.now() },
) {
    private val file: File get() = File(store.dir, FILE)

    /** The key of the card he selected on the Floor tab (voice acts on it), else null. */
    @Volatile var selectedKey: String? = null

    /** The selected card in the cached list. */
    fun selectedItem(): FloorItem? = selectedKey?.let { k -> items()?.firstOrNull { it.key == k } }

    // ------------------------------------------------------------ the list

    /** The cached list, or an empty never-loaded view. */
    fun cached(problem: String? = null): FloorView {
        val c = readCache() ?: return FloorView(emptyList(), null, fromCache = true, problem = problem)
        return FloorView(c.items, parseTime(c.fetchedAt), fromCache = true, problem = problem)
    }

    /** The cached items for the voice resolver; null when Floor never loaded. */
    fun items(): List<FloorItem>? = readCache()?.items

    /** floor_list now. On any failure the cached list, with one line saying why. */
    suspend fun refresh(): FloorView = when (val r = door.call(DoorTool.FLOOR_LIST, JsonObject(emptyMap()), McpClient.SESSION_FLOOR)) {
        is DoorResult.Ok -> {
            val list = FloorModels.decode(r.structured)
            if (list == null) cached(UNREADABLE)
            else {
                val at = clock().truncatedTo(ChronoUnit.SECONDS)
                writeCache(FloorCache(at.toString(), list.items))
                FloorView(list.items, at, fromCache = false)
            }
        }
        is DoorResult.ToolError -> cached(r.words)
        DoorResult.Unauthorized -> cached(CaptureSync.DOOR_REFUSED)
        is DoorResult.NotSent, is DoorResult.Unconfirmed -> cached(OFFLINE)
        is DoorResult.NotConfigured -> cached(r.reason)
    }

    // ------------------------------------------------------------ presses

    /** floor_act ops (tap or voice) still in the outbox. */
    fun pressOps(): List<OutboxOp> = store.ops().filter { it.kind == OpKind.DOOR && toolOf(it) == DoorTool.FLOOR_ACT }

    /** Op ids of the presses in the outbox: the tab refreshes when one of them leaves. */
    fun pressIds(): Set<String> = pressOps().mapTo(HashSet()) { it.opId }

    /** The same action on the same target already in the outbox. */
    fun queuedPress(action: String, target: String): OutboxOp? =
        pressOps().firstOrNull { op -> argsOf(op)?.let { FloorModels.actOf(it) } == (action to target) }

    /**
     * His tap on an offered action. [note] is required for hold and reject.
     * Nothing leaves the phone when the action is not offered in the cached
     * list or a note is missing.
     */
    suspend fun press(action: String, target: String, note: String?): PressOutcome {
        val hit = items()?.let { FloorModels.offered(it, action, target) }
            ?: return PressOutcome(PressState.REFUSED, NOT_OFFERED, view = refresh())
        val (item, offered) = hit
        val n = note?.trim()?.ifEmpty { null }
        if (FloorModels.needsNote(offered) && n == null) {
            return PressOutcome(PressState.ASK, noteLine(offered, item))
        }
        queuedPress(action, target)?.let { return settle(it.opId, item, offered, null) }
        val op = store.doorOp(null, DoorTool.FLOOR_ACT, FloorModels.actArgs(action, target, n))
        store.enqueue(op)
        return settle(op.opId, item, offered, runPass())
    }

    /** His Retry on an unconfirmed press: queued again and sent by a pass now. */
    suspend fun retry(opId: String): PressOutcome {
        val op = store.op(opId)
        val act = op?.let { argsOf(it) }?.let { FloorModels.actOf(it) }
        val hit = act?.let { (a, t) -> items()?.let { FloorModels.offered(it, a, t) } }
        if (op == null || act == null) return PressOutcome(PressState.REFUSED, NOT_OFFERED, view = refresh())
        store.retry(opId)
        val item = hit?.first ?: FloorItem(key = act.second, title = act.second)
        val offered = hit?.second ?: FloorAction(action = act.first, label = act.first, target = act.second)
        return settle(opId, item, offered, runPass())
    }

    private suspend fun runPass(): PassResult? = try {
        pass()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * Where [opId] stands after a pass (ours, or the worker's when it took
     * the op first): still in the outbox, refused (rejected.jsonl keeps the
     * door's words), or gone with its final good answer.
     */
    private suspend fun settle(opId: String, item: FloorItem, offered: FloorAction, res: PassResult?): PressOutcome {
        val answer = res?.door?.firstOrNull { it.opId == opId }?.result
        val name = FloorModels.shortName(item.title)
        val label = offered.label.ifBlank { offered.action }
        val left = store.op(opId)
        if (left != null) {
            if (left.state == OpState.UNCONFIRMED) return PressOutcome(PressState.UNCONFIRMED, UNCONFIRMED_LINE, opId)
            val why = when (answer) {
                DoorResult.Unauthorized -> CaptureSync.DOOR_REFUSED
                is DoorResult.NotConfigured -> answer.reason
                else -> res?.error?.takeIf { it == CaptureSync.DOOR_REFUSED }
            }
            return if (why != null) PressOutcome(PressState.STOPPED, "$label is kept on the phone: $why.", opId)
            else PressOutcome(PressState.QUEUED, "$label for $name waits on the phone; it goes when the door answers.", opId)
        }
        val refused = store.rejected().lastOrNull { it.op.opId == opId }
        if (refused != null) return PressOutcome(PressState.REFUSED, refused.error, opId, refresh())
        val ok = answer as? DoorResult.Ok
        val pending = ok?.pending ?: offered.needsApproval
        if (pending) return PressOutcome(PressState.WAITING, "$label for $name: $WAITING_LINE.", opId, refresh())
        val message = (ok?.structured?.get("message") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        return PressOutcome(PressState.LANDED, message ?: "$label sent for $name.", opId, refresh())
    }

    // ------------------------------------------------------------ cache file

    /** The file's content once read or written, so the voice path reads no file on the main thread. */
    @Volatile private var memo: FloorCache? = null

    private fun readCache(): FloorCache? = memo ?: synchronized(LOCK) {
        val f = file
        if (!f.exists()) null
        else runCatching { ContractJson.decodeFromString(FloorCache.serializer(), f.readText()) }.getOrNull()
            ?.also { memo = it }
    }

    private fun writeCache(c: FloorCache) = synchronized(LOCK) {
        memo = c
        store.dir.mkdirs()
        val tmp = File(store.dir, "$FILE.tmp")
        tmp.writeText(ContractJson.encodeToString(FloorCache.serializer(), c))
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    companion object {
        const val FILE = "floor.json"
        const val OFFLINE = "No connection to the door"
        const val UNREADABLE = "The door answered with a list this phone cannot read"
        const val NOT_OFFERED = "That action is no longer offered for this card."
        const val WAITING_LINE = "waiting for the second agent"
        const val UNCONFIRMED_LINE = "The press left the phone but no answer came back. Refresh to see if it took, or Retry."

        private val LOCK = Any()

        fun noteLine(a: FloorAction, item: FloorItem): String =
            "${a.label.ifBlank { a.action }} needs a note for ${FloorModels.shortName(item.title)}: say or type why."

        private fun toolOf(op: OutboxOp): String? = (op.body["tool"] as? JsonPrimitive)?.contentOrNull

        private fun argsOf(op: OutboxOp): JsonObject? =
            runCatching { ContractJson.decodeFromJsonElement(DoorBody.serializer(), op.body).arguments }.getOrNull()

        private fun parseTime(s: String): Instant? =
            runCatching { Instant.parse(s) }.getOrNull() ?: runCatching { OffsetDateTime.parse(s).toInstant() }.getOrNull()

        @Volatile private var instance: FloorRepo? = null

        /** The app's repo: the shared capture store, the built-in door, and a capture pass. */
        fun get(context: Context): FloorRepo {
            val app = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: FloorRepo(
                    store = CaptureSyncWorker.store(app),
                    door = CaptureSyncWorker.door(),
                    pass = { CaptureSyncWorker.sync(app).pass() },
                ).also { instance = it }
            }
        }
    }
}
