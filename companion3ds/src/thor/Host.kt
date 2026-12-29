package thor

/*
 * PokeDaisy's own 3DS companion on the AYN Thor's bottom screen, from the Android app's sources: the same
 * CompanionScreen, the same COMPANION / GAME SCREEN switch (DsTouchPane, the shared form of Android's NdsBottomHost), and
 * the same reads (Gen6Reader, Gen6Text, N3dsCompanionData, the cart's icons and Town Map) as N3dsSession's sampler. Built
 * with upstream's ui-preview (a Compose Desktop build of the app's UI) and started by the Linux frontend for a 3DS game.
 *
 * The frontend runs the game. This process asks it for the game's memory and draws the bottom screen:
 *   stdout -> frontend: 'R' id n (addr len)*n   read memory        'M' id root      the loaded modules
 *                       'L' len utf8            a log line         'F'              a new picture in the shared file
 *                       'W' id addr len bytes   write memory (answered 'D' id 1 ok-byte)
 *                       'T' down x y            the game's touch screen pressed at x y of 320 x 240 (or let go)
 *                       'N' len utf8            a notice on the top screen
 *                       'S' / 'O' id len path   a state saved to / loaded from path (answered 'D' id 1 ok-byte)
 *                       'A' op slot             a STATES tab tap: 0 save, 1 load, 2 delete, 3 undo save, 4 undo load
 *   stdin  <- frontend: 'D' id len bytes        a read's answer (len 0xFFFFFFFF: none)
 *                       'P' action x y          a finger on the bottom screen (0 down, 1 move, 2 up; its pixels)
 *                       'X'                     the game's X pressed (the X menu opening)
 *                       'K'                     a state was loaded
 *                       'J'                     a STATES tab tap done
 *                       'Q'                     the game is closing
 * Every number big-endian. The shared file: a 64-byte header (little-endian: seq, the buffer it's in, width, height,
 * the game screen's place x y w h, 1 while the game screen shows) and two pictures (XRGB words).
 */

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Density
import com.pokedaisy.app.companion.data.SnapshotView
import com.pokedaisy.app.n3ds.Gen6Icons
import com.pokedaisy.app.n3ds.Gen6Moves
import com.pokedaisy.app.n3ds.Gen6Personal
import com.pokedaisy.app.n3ds.Gen6Reader
import com.pokedaisy.app.n3ds.Gen6Text
import com.pokedaisy.app.n3ds.Gen6TownMap
import com.pokedaisy.app.n3ds.Gen6Zones
import com.pokedaisy.app.n3ds.N3dsCart
import com.pokedaisy.app.n3ds.N3dsCompanionData
import com.pokedaisy.app.n3ds.N3dsLayout
import com.pokedaisy.app.n3ds.N3dsBag
import com.pokedaisy.app.n3ds.N3dsParty
import com.pokedaisy.app.n3ds.N3dsRepelRefill
import com.pokedaisy.app.n3ds.N3dsWild
import com.pokedaisy.app.n3ds.SmTownMap
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okio.Path.Companion.toOkioPath
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

// ---- the link to the frontend ----------------------------------------------------------------------------------------

object Link {
    private val out = DataOutputStream(java.io.BufferedOutputStream(object : java.io.OutputStream() {
        private val to = java.io.FileOutputStream(java.io.FileDescriptor.out)
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) { busy = true; try { to.write(b, off, len) } finally { busy = false } }
    }, 1 shl 16))
    private val ids = AtomicInteger(1)
    private val waiting = ConcurrentHashMap<Int, CompletableFuture<ByteArray?>>()
    val pointers = ConcurrentLinkedQueue<Triple<Int, Float, Float>>()
    @Volatile var quit = false
    /** A write waits for the frontend, which reads between two frames of the game: its menu is open, or the game loads. */
    @Volatile var busy = false
        private set
    @Volatile var onX: () -> Unit = {}
    @Volatile var onStateLoaded: () -> Unit = {}
    @Volatile var onSlotDone: () -> Unit = {}

    fun start() {
        Thread({
            val input = DataInputStream(java.io.BufferedInputStream(System.`in`, 1 shl 16))
            try {
                while (true) {
                    when (input.readUnsignedByte().toChar()) {
                        'D' -> {
                            val id = input.readInt()
                            val len = input.readInt()
                            val data = if (len == -1) null else ByteArray(len).also { input.readFully(it) }
                            waiting.remove(id)?.complete(data)
                        }
                        'P' -> {
                            val action = input.readUnsignedByte()
                            val x = input.readInt()
                            val y = input.readInt()
                            pointers += Triple(action, x.toFloat(), y.toFloat())
                        }
                        'X' -> onX()
                        'K' -> onStateLoaded()
                        'J' -> onSlotDone()
                        'Q' -> break
                    }
                }
            } catch (_: Exception) {}
            quit = true
            waiting.values.forEach { it.complete(null) }
        }, "link-in").apply { isDaemon = true }.start()
    }

    private fun ask(write: (Int) -> Unit): ByteArray? = ask(2, write)

    private fun ask(seconds: Long, write: (Int) -> Unit): ByteArray? {
        if (quit) return null
        val id = ids.getAndIncrement()
        val f = CompletableFuture<ByteArray?>()
        waiting[id] = f
        synchronized(out) { write(id); out.flush() }
        return try { f.get(seconds, TimeUnit.SECONDS) } catch (_: Exception) { waiting.remove(id); null }
    }

    /** N3dsNative.readMemory's: (address, length) pairs, their bytes one after another; null without a game. */
    fun readMemory(ranges: IntArray): ByteArray? = ask { id ->
        out.writeByte('R'.code); out.writeInt(id); out.writeInt(ranges.size / 2)
        for (i in 0 until ranges.size / 2 * 2) out.writeInt(ranges[i])
    }

    /** N3dsNative.modules': the modules loaded after the static module at [root], one a line. */
    fun modules(root: Int): String? = ask { id ->
        out.writeByte('M'.code); out.writeInt(id); out.writeInt(root)
    }?.decodeToString()

    /** N3dsNative.writeMemory's: [data] at [address]; false where it wasn't written. */
    fun writeMemory(address: Int, data: ByteArray): Boolean = ask { id ->
        out.writeByte('W'.code); out.writeInt(id); out.writeInt(address); out.writeInt(data.size); out.write(data)
    }?.let { it.size == 1 && it[0].toInt() == 1 } == true

    /** The game's touch screen pressed at ([x], [y]) of its 320 x 240, or let go (N3dsBattleTaps' touch). */
    fun touch(down: Boolean, x: Int, y: Int) = synchronized(out) {
        out.writeByte('T'.code); out.writeByte(if (down) 1 else 0); out.writeInt(x); out.writeInt(y); out.flush()
    }

    /** A STATES tab tap, done by the frontend between two frames. */
    fun slot(op: Int, index: Int) = synchronized(out) {
        out.writeByte('A'.code); out.writeByte(op); out.writeByte(index); out.flush()
    }

    /** A notice on the top screen (the app's HUD message). */
    fun notice(s: String) = synchronized(out) {
        val b = s.encodeToByteArray()
        out.writeByte('N'.code); out.writeInt(b.size); out.write(b); out.flush()
    }

    /** The game's state saved to / loaded from [path] by the frontend, between two frames; false where it failed. */
    fun state(save: Boolean, path: String): Boolean = ask(30) { id ->
        val b = path.encodeToByteArray()
        out.writeByte(if (save) 'S'.code else 'O'.code); out.writeInt(id); out.writeInt(b.size); out.write(b)
    }?.let { it.size == 1 && it[0].toInt() == 1 } == true

    fun frame() = synchronized(out) { out.writeByte('F'.code); out.flush() }

    fun log(s: String) = synchronized(out) {
        val b = s.encodeToByteArray()
        out.writeByte('L'.code); out.writeInt(b.size); out.write(b); out.flush()
    }
}

fun readInt(addr: Int): Int? = Link.readMemory(intArrayOf(addr, 4))?.takeIf { it.size == 4 }
    ?.let { java.nio.ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).getInt(0) }

// ---- the game's snapshot: N3dsSession's sampler, scene and battle reads (PokeDaisy 1.7.2), N3dsNative -> Link ----------

class Session(val rom: File, val titleId: Long, private val appFiles: File) {
    private val layout = N3dsLayout.forTitle(titleId)
    var snapshot by mutableStateOf(SnapshotView(connected = true, game = N3dsCart.kindOf(titleId)))
        private set
    /** Each new snapshot, as the app's onSnapshot (its n3dsObserve): set by main. */
    @Volatile var observe: (SnapshotView) -> Unit = {}
    private fun show(v: SnapshotView) { snapshot = v; observe(v) }
    /** The tap check's (no game): a snapshot shown as if the game had given it. */
    fun preview(v: SnapshotView) = show(v)
    private var frames = 0L
    private fun log(s: String) = Link.log(s)
    private fun now() = System.currentTimeMillis()

    fun start() {
        for ((name, body) in listOf("sampler" to ::sampler, "scenes" to ::scenes)) Thread({
            // One bad read (a menu loading, a state, a bag no one has seen before) ends that pass, not the companion.
            var told = ""
            while (!Link.quit) {
                try { body() } catch (e: Throwable) {
                    val what = e.toString() + e.stackTrace.firstOrNull()
                    if (what != told) { told = what; log("$name failed: ${trace(e)}") }
                    try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                }
            }
        }, name).apply { isDaemon = true }.start()
    }

    /** The game's addresses: the cart's own ([Gen6Reader.configFor]), or with an update installed where [findGame] found them. */
    @Volatile private var config: Gen6Reader.Config? = Gen6Reader.configFor(titleId)
    private var moduleFound = false
    private var dataFound = false
    private var moduleAt = 0
    private var dataShift = 0
    private var searchedAt = 0L

    /** N3dsSession.findGame: an update installed moves the game's data; looked for nearby every two seconds. */
    private fun findGame() {
        val c = Gen6Reader.configFor(titleId) ?: return
        val t = now()
        if (moduleFound && dataFound || t - searchedAt < 2000L) return
        searchedAt = t
        if (!moduleFound && c.staticModule != 0) Gen6Reader.findModule(c, gameMemory)?.let { at -> moduleFound = true; moduleAt = at }
        if (!dataFound) Gen6Reader.findShift(c, gameMemory)?.let { by -> dataFound = true; dataShift = by }
        val next = Gen6Reader.updated(c, dataShift, if (moduleFound) moduleAt else c.staticModule)
        if (next == config) return
        config = next
        log("3ds game: not where it's mapped (an update?): data %+d, module 0x%08X (mapped 0x%08X)".format(dataShift, next.staticModule, c.staticModule))
    }

    // ---- the scene (N3dsSession's scene thread: the field, the X menu, the game holding the player) -----------------

    @Volatile var scene: Gen6Reader.Scene = Gen6Reader.Scene.FIELD
        private set
    @Volatile var fieldHeld = false
        private set
    private var freeReads = 0
    /** The X menu's press, told by the frontend ('X'): the app's xPressedAt. */
    @Volatile var xPressedAt = 0L

    private fun fieldMenu(config: Gen6Reader.Config): ByteArray? {
        if (config.fieldMenuWord != 0) {
            val menu = Gen6Reader.chained(config.fieldMenuWord, config.fieldMenuPath, ::readInt) ?: return null
            val hold = Gen6Reader.chained(config.fieldHold, config.fieldHoldPath, ::readInt) ?: return null
            return Link.readMemory(intArrayOf(menu, 1, hold, 1))
        }
        if (config.fieldMenuRoot == 0) return null
        val root = Link.readMemory(intArrayOf(config.fieldMenuRoot, 4))?.takeIf { it.size == 4 } ?: return null
        val obj = java.nio.ByteBuffer.wrap(root).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
        if (obj !in 0x08000000 until 0x0A000000) return null
        return Link.readMemory(intArrayOf(obj + config.fieldMenuOffset, Gen6Reader.FIELD_MENU_BYTES))
    }

    /** WILD ENCOUNTERS ([N3dsWild]): the player's setting. */
    @Volatile var wantsWild: () -> Boolean = { true }
    val wildSupported: Boolean get() = N3dsWild.tableFor(Gen6Reader.configFor(titleId)) != null
    private var wildAt = 0
    private var wildLookedAt = 0L

    private fun keepWild(t: N3dsWild.Table) {
        fun at(a: Int) = Link.readMemory(intArrayOf(a, t.bytes.size))?.takeIf { it.size == t.bytes.size }
        fun known(b: ByteArray?) = b != null && (b.contentEquals(t.bytes) || b.contentEquals(t.off))
        if (wildAt == 0) wildAt = t.address
        var cur = at(wildAt)
        if (!known(cur)) {
            val ms = now()
            if (ms - wildLookedAt < 2000L) return
            wildLookedAt = ms
            val from = t.address - N3dsWild.WINDOW
            val around = Link.readMemory(intArrayOf(from, 2 * N3dsWild.WINDOW)) ?: return
            wildAt = N3dsWild.find(t, from, around) ?: return
            cur = at(wildAt)
        }
        val on = wantsWild()
        val want = N3dsWild.change(t, cur ?: return, on) ?: return
        val ok = Link.writeMemory(wildAt, want)
        log("3ds wild encounters ${if (on) "on" else "off"}: ${if (ok) "set" else "not written"}")
    }

    // The scene thread: the scene, the hold, WILD ENCOUNTERS, the battle, AUTO REFILL's watch.
    private fun scenes() {
        var seen: Gen6Reader.Scene? = null
        var streak = 0
        var sceneTold = false
        while (!Link.quit) {
            val config = config
            if (config != null && config.staticModule != 0) {
                val modules = Link.modules(config.staticModule)
                if (modules != null) {
                    val list = modules.split('\n')
                    val onField = list.contains(config.fieldModule)
                    fieldIn = onField
                    if (onField) N3dsWild.tableFor(config)?.let { keepWild(it) }
                    val menu = if (onField) fieldMenu(config) else null
                    val read = Gen6Reader.menuFromX(config, scene, Gen6Reader.sceneOf(modules, menu, config), now() - xPressedAt)
                    streak = if (read == seen) streak + 1 else 1
                    val needed = when {
                        scene == Gen6Reader.Scene.SCREEN && read == Gen6Reader.Scene.FIELD -> 11
                        scene == Gen6Reader.Scene.MENU && read == Gen6Reader.Scene.FIELD -> 3
                        else -> 2
                    }
                    if (read != null && (read != scene || !sceneTold) && streak >= needed) {
                        scene = read
                        sceneTold = true
                        log("scene: $read")
                    }
                    seen = read
                    val holdAt = if (onField && config.fieldHold != 0) Gen6Reader.chained(config.fieldHold, config.fieldHoldPath, ::readInt) else null
                    val heldNow = holdAt != null &&
                        (Link.readMemory(intArrayOf(holdAt, 4))?.takeIf { it.size == 4 }?.let { Gen6Reader.holdsField(config, it[0].toInt()) } == true)
                    freeReads = if (heldNow) 0 else freeReads + 1
                    fieldHeld = heldNow || freeReads < 3
                    readBattle(config, if (list.contains(config.battleModule)) modules else null)
                    watchRepel(config)
                }
            }
            try { Thread.sleep(100) } catch (_: InterruptedException) { break }
        }
    }

    // ---- AUTO REFILL (N3dsSession.watchRepel / refillRepel and the activity's n3dsAutoRefill) ------------------------

    @Volatile var wantsRefill: () -> Boolean = { false }
    private var repelTold = 0
    private var repelPrevious = 0
    private var repelKind: Int? = null

    val repelKnown: Boolean get() = config?.takeIf { it.shift == 0 }?.save?.let { it.repel >= 0 } == true

    private fun watchRepel(config: Gen6Reader.Config) {
        if (scene != Gen6Reader.Scene.FIELD || fieldHeld || battle != null || (lastView?.repelSteps ?: 0) == 0) { repelTold = 0; return }
        val steps = readRepel(config) ?: return
        if (steps != repelTold && steps in 1..com.pokedaisy.app.companion.data.RepelRefill.REFILL_AT) autoRefill(steps)
        repelTold = steps
    }

    private fun autoRefill(steps: Int) {
        val snap = lastView ?: return
        val kinds = com.pokedaisy.app.companion.data.GEN4_REPEL_KINDS
        if (steps == 0) repelKind = null
        else if (repelPrevious == 0) repelKind = com.pokedaisy.app.companion.data.RepelRefill.kindOf(kinds, steps)
        repelPrevious = steps
        if (battle != null || steps !in 1..com.pokedaisy.app.companion.data.RepelRefill.REFILL_AT) return
        if (!wantsRefill()) return
        val next = com.pokedaisy.app.companion.data.RepelRefill.pick(kinds, { id -> snap.items.any { it.itemId == id && it.quantity > 0 } }, repelKind) ?: return
        if (runCatching { refillRepel(next.first, next.second) }.getOrDefault(false)) repelKind = next.first
    }

    fun refillRepel(item: Int, steps: Int): Boolean = synchronized(bagLock) {
        val c = config?.takeIf { it.shift == 0 } ?: return false
        val blocks = c.save?.takeIf { it.repel >= 0 } ?: return false
        if (scene != Gen6Reader.Scene.FIELD || fieldHeld || battle != null) return false
        val pocket = c.pockets.firstOrNull { it.companionPocket == com.pokedaisy.app.companion.data.POCKET_ITEMS } ?: return false
        val pocketAt = c.bag + pocket.offset
        val counter = Link.readMemory(intArrayOf(c.bag + blocks.repel, 2)) ?: return false
        val entries = Link.readMemory(intArrayOf(pocketAt, pocket.capacity * 4)) ?: return false
        val plan = N3dsRepelRefill.plan(counter + entries, pocket.capacity, c.bagGen7, item, steps * blocks.repelPerStep,
            atMost = com.pokedaisy.app.companion.data.RepelRefill.REFILL_AT * blocks.repelPerStep, max = blocks.repelMax) ?: return false
        if (!Link.writeMemory(pocketAt + plan.pocketFrom, plan.pocketBytes)) return false
        val ok = Link.writeMemory(c.bag + blocks.repel, plan.count)
        log("3ds auto refill: item $item, +$steps steps, ${if (ok) "written" else "count not written"}")
        return ok
    }

    // ---- the bag on the party ([N3dsBag]) and the party itself ([N3dsParty]): N3dsSession's, N3dsNative -> Link -------

    private val itemData by lazy { com.pokedaisy.app.n3ds.Gen6Items.load(rom, layout) }
    @Volatile private var itemsRead: List<com.pokedaisy.app.n3ds.Gen6Items.Item>? = null
    private fun readItems() { if (itemsRead == null && moveData != null) itemsRead = itemData }

    fun canUse(id: Int): Boolean = N3dsBag.canUse(itemsRead, id)
    fun picksMove(id: Int): Boolean = N3dsBag.picksMove(itemsRead, id)
    fun canHold(id: Int): Boolean = N3dsBag.canHold(itemsRead, id)
    val bagWorks: Boolean get() = itemsRead != null

    private val freeField: Boolean get() = scene == Gen6Reader.Scene.FIELD && !fieldHeld && battle == null

    private fun basePp(move: Int) = moveData?.getOrNull(move)?.pp ?: 0

    private fun bagState(): N3dsBag.State? =
        Gen6Reader.configFor(titleId)?.let { c -> N3dsBag.state(c, Link.readMemory(N3dsBag.ranges(c))) }

    private fun notNow() = if (battle != null) com.pokedaisy.app.companion.data.ItemUseResult.IN_BATTLE else com.pokedaisy.app.companion.data.ItemUseResult.NOT_NOW

    fun itemTargets(id: Int, give: Boolean): com.pokedaisy.app.companion.data.PartyTargets {
        val items = itemsRead
        if (!freeField) return com.pokedaisy.app.companion.data.PartyTargets(notNow())
        val s = bagState()
        if (items == null || s == null) return com.pokedaisy.app.companion.data.PartyTargets(com.pokedaisy.app.companion.data.ItemUseResult.FAILED)
        return N3dsBag.targets(s, items, id, give, ::basePp)
    }

    fun heldItems(): com.pokedaisy.app.companion.data.PartyTargets {
        val items = itemsRead
        val s = bagState()
        if (items == null || s == null) return com.pokedaisy.app.companion.data.PartyTargets(com.pokedaisy.app.companion.data.ItemUseResult.FAILED)
        return N3dsBag.held(s, items)
    }

    fun useItem(id: Int, t: com.pokedaisy.app.companion.data.PartyTarget, move: Int) = bagJob("use $id") { s, items -> N3dsBag.use(s, items, id, t, move, ::basePp) }
    fun giveItem(id: Int, t: com.pokedaisy.app.companion.data.PartyTarget) = bagJob("give $id") { s, items -> N3dsBag.give(s, items, id, t) }
    fun takeItem(t: com.pokedaisy.app.companion.data.PartyTarget) = bagJob("take") { s, items -> N3dsBag.take(s, items, t) }

    fun useRepel(id: Int, steps: Int) = bagJob("repel $id") { s, _ ->
        val repel = s.c.save?.repel ?: -1
        N3dsBag.useRepel(s, id, steps, (if (repel < 0) null else Link.readMemory(intArrayOf(s.c.bag + repel, 2))) ?: ByteArray(0))
    }

    private fun bagJob(what: String, plan: (N3dsBag.State, List<com.pokedaisy.app.n3ds.Gen6Items.Item>) -> N3dsBag.Plan): com.pokedaisy.app.companion.data.ItemUseOutcome {
        fun out(r: com.pokedaisy.app.companion.data.ItemUseResult) = com.pokedaisy.app.companion.data.ItemUseOutcome(r)
        val items = itemsRead ?: return out(com.pokedaisy.app.companion.data.ItemUseResult.FAILED)
        return fieldJob(what, { out(notNow()) }, out(com.pokedaisy.app.companion.data.ItemUseResult.FAILED)) { s -> plan(s, items).let { it.outcome to it.writes } }
    }

    private fun <R> fieldJob(what: String, notNow: () -> R, failed: R, plan: (N3dsBag.State) -> Pair<R, List<N3dsBag.Write>>): R = synchronized(bagLock) {
        if (!freeField) return notNow()
        val s = bagState() ?: return failed
        val (result, writes) = plan(s)
        if (writes.isEmpty()) return result
        if (!freeField) return notNow()
        val checked = writes.filter { !it.counts }
        val ok = writes.all { Link.writeMemory(it.address, it.bytes) } &&
            Link.readMemory(checked.flatMap { listOf(it.address, it.bytes.size) }.toIntArray())
                ?.contentEquals(checked.fold(ByteArray(0)) { a, w -> a + w.bytes }) == true
        if (!ok) writes.forEach { Link.writeMemory(it.address, it.before) }
        log("3ds party: $what, $result${if (ok) "" else ", not written"}")
        return if (ok) result else failed
    }
    private val bagLock = Any()

    /** N3dsSession.tidyBag: what TAKE put in the wrong pocket of Omega Ruby / Alpha Sapphire's bag (1.7.1 to 1.7.2's first
     * betas), back in its own; once the player stands on the free field, after a start and after a state. */
    private fun tidyBag() {
        val items = itemsRead ?: return
        if (bagTidied || !fieldIn || !freeField || config?.let { it.bagGen7 || it.shift != 0 } != false) return
        fieldJob("bag pockets", { }, Unit) { s -> bagTidied = true; Unit to N3dsBag.tidy(s, items) }
    }
    @Volatile private var bagTidied = false
    @Volatile private var fieldIn = false
    fun stateLoaded() { bagTidied = false }

    private fun centerJob(what: String, edit: (N3dsBag.State) -> N3dsParty.Edit<com.pokedaisy.app.companion.data.CenterResult>): com.pokedaisy.app.companion.data.CenterResult = fieldJob(
        what, { if (battle != null) com.pokedaisy.app.companion.data.CenterResult.IN_BATTLE else com.pokedaisy.app.companion.data.CenterResult.NOT_NOW }, com.pokedaisy.app.companion.data.CenterResult.FAILED,
    ) { s -> edit(s).let { it.result to it.writes } }

    val partyWorks: Boolean get() = itemsRead != null
    private val hmMoves: Set<Int> get() = codeRead?.machines?.drop(100)?.toSet().orEmpty()
    fun isHmMove(move: Int): Boolean = move in hmMoves
    private fun moveSeen(slot: Int, index: Int): Int = lastView?.party?.getOrNull(slot)?.moves?.getOrNull(index)?.id ?: 0

    fun heal() = centerJob("heal") { N3dsParty.heal(it, ::basePp) }
    fun forget(slot: Int, personality: Long, index: Int, move: Int) = centerJob("forget") { N3dsParty.forget(it, slot, personality, index, move, hmMoves) }
    fun relearn(slot: Int, personality: Long, move: Int, over: Int): com.pokedaisy.app.companion.data.CenterResult {
        val seen = moveSeen(slot, over)
        return centerJob("relearn") { N3dsParty.relearn(it, slot, personality, move, over, seen, hmMoves, ::basePp) }
    }

    fun relearnable(mon: com.pokedaisy.app.companion.data.MonView): List<Int>? {
        val lists = com.pokedaisy.app.n3ds.Gen6Dex.levelUp(rom, layout) ?: return null
        val form = bagState()?.let { N3dsParty.formOf(it, mon.personality, mon.species) } ?: 0
        return N3dsParty.relearnable(lists.getOrNull(Gen6Personal.index(personalInfo, mon.species, form)) ?: lists.getOrNull(mon.species) ?: return null,
            mon.level, mon.moves.map { it.id })
    }

    fun nickname(slot: Int, personality: Long, name: String, speciesName: String): com.pokedaisy.app.companion.data.CenterResult {
        val c = Gen6Reader.configFor(titleId) ?: return com.pokedaisy.app.companion.data.CenterResult.FAILED
        val status = Link.readMemory(intArrayOf(c.myStatus, 0x170))?.takeIf { it.size == 0x170 } ?: return com.pokedaisy.app.companion.data.CenterResult.FAILED
        val id = java.nio.ByteBuffer.wrap(status).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
        val trainer = String(status, c.nameAt, 24, Charsets.UTF_16LE).substringBefore('\u0000')
        if (trainer.isEmpty()) return com.pokedaisy.app.companion.data.CenterResult.FAILED
        return centerJob("nickname") { N3dsParty.nickname(it, slot, personality, name, speciesName, id, trainer) }
    }

    fun hatch(slot: Int, personality: Long): com.pokedaisy.app.companion.data.HatchResult = fieldJob("hatch", { com.pokedaisy.app.companion.data.HatchResult.NOT_NOW }, com.pokedaisy.app.companion.data.HatchResult.FAILED) { s ->
        N3dsParty.hatch(s, slot, personality).let { it.result to it.writes }
    }

    fun reorderMoves(slot: Int, personality: Long, from: Int, to: Int): com.pokedaisy.app.companion.data.MoveOrderResult = fieldJob(
        "moves", { if (battle != null) com.pokedaisy.app.companion.data.MoveOrderResult.IN_BATTLE else com.pokedaisy.app.companion.data.MoveOrderResult.NOT_NOW }, com.pokedaisy.app.companion.data.MoveOrderResult.FAILED,
    ) { s -> N3dsParty.reorderMoves(s, slot, personality, from, to).let { it.result to it.writes } }

    fun swapParty(a: Int, personalityA: Long, b: Int, personalityB: Long): com.pokedaisy.app.companion.data.PartySwapResult = fieldJob(
        "order", { if (battle != null) com.pokedaisy.app.companion.data.PartySwapResult.IN_BATTLE else com.pokedaisy.app.companion.data.PartySwapResult.NOT_NOW }, com.pokedaisy.app.companion.data.PartySwapResult.FAILED,
    ) { s -> N3dsParty.swap(s, a, personalityA, b, personalityB).let { it.result to it.writes } }

    private fun machineOf(id: Int): Int = codeRead?.machines?.indices?.firstOrNull { com.pokedaisy.app.n3ds.Gen6Code.machineItem(it) == id } ?: -1
    fun canTeach(id: Int): Boolean = partyWorks && machineOf(id) >= 0

    private fun canLearn(machine: Int): (Int, Int) -> Boolean = { species, form ->
        val record = personalInfo?.getOrNull(Gen6Personal.index(personalInfo, species, form))
        record != null && record.machines.getOrElse(machine / 8) { 0 }.toInt() shr (machine % 8) and 1 != 0
    }

    fun teachTargets(id: Int): com.pokedaisy.app.companion.data.PartyTargets {
        if (!freeField) return com.pokedaisy.app.companion.data.PartyTargets(notNow())
        val n = machineOf(id)
        val s = bagState()
        if (n < 0 || s == null) return com.pokedaisy.app.companion.data.PartyTargets(com.pokedaisy.app.companion.data.ItemUseResult.FAILED)
        return N3dsParty.teachTargets(s, codeRead!!.machines[n], hmMoves, canLearn(n))
    }

    fun teach(id: Int, t: com.pokedaisy.app.companion.data.PartyTarget, over: Int): com.pokedaisy.app.companion.data.ItemUseOutcome {
        val n = machineOf(id)
        if (n < 0) return com.pokedaisy.app.companion.data.ItemUseOutcome(com.pokedaisy.app.companion.data.ItemUseResult.FAILED)
        val seen = moveSeen(t.slot, over)
        return fieldJob("machine $id", { com.pokedaisy.app.companion.data.ItemUseOutcome(notNow()) }, com.pokedaisy.app.companion.data.ItemUseOutcome(com.pokedaisy.app.companion.data.ItemUseResult.FAILED)) { s ->
            N3dsParty.useMachine(s, id, codeRead!!.machines[n], t, over, seen, hmMoves, canLearn(n), ::basePp).let { com.pokedaisy.app.companion.data.ItemUseOutcome(it.result) to it.writes }
        }
    }

    @Volatile private var battle: Gen6Reader.Battle? = null

    @Volatile private var ownObjects: List<Int> = emptyList()
    private val ownRecordAt = HashMap<Int, Int>()
    private val ownRead = HashMap<Int, Gen6Reader.BattleMon>()
    private var ownPass = 0
    private var recordAt: Map<Int, Int> = emptyMap()
    @Volatile private var ownNow: Map<Int, Gen6Reader.BattleMon> = emptyMap()

    private fun readOwn(config: Gen6Reader.Config, players: List<Gen6Reader.BattleMon>): Boolean {
        val lead = players.firstOrNull()
        if (lead == null || lead.source == 0) {
            if (battle == null && ownObjects.isNotEmpty()) { ownObjects = emptyList(); ownRecordAt.clear(); ownRead.clear(); ownPass = 0 }
            return false
        }
        val slow = ownPass++ % 10 == 0
        if (lead.source !in ownObjects) {
            if (!slow && lead.source in ownRecordAt) return false
            ownRecordAt.clear()
            ownRead.clear()
            ownObjects = Gen6Reader.playerList(config, lead, gameMemory).orEmpty()
            if (ownObjects.isEmpty()) { ownRecordAt[lead.source] = 0; return false }
        }
        for (p in players) {
            if (p.source !in ownObjects) continue
            recordAt[p.source]?.let { ownRecordAt[p.source] = it }
            ownRead[p.source] = p
        }
        val out = players.map { it.source }
        val others = if (slow) ownRecordAt.filter { it.key !in out && it.value != 0 }.toList() else emptyList()
        if (others.isNotEmpty()) {
            val size = Gen6Reader.battleMonBytes(config)
            val bytes = Link.readMemory(others.flatMap { listOf(it.second, size) }.toIntArray())
            if (bytes != null && bytes.size >= others.size * size) others.forEachIndexed { i, (source, _) ->
                Gen6Reader.battleMon(bytes.copyOfRange(i * size, (i + 1) * size), config)?.takeIf { it.source == source }?.let { ownRead[source] = it }
            }
        }
        val now = HashMap<Int, Gen6Reader.BattleMon>()
        ownObjects.forEachIndexed { i, obj -> ownRead[obj]?.let { now[i] = it } }
        if (now == ownNow) return false
        ownNow = now
        return true
    }

    private fun readBattle(config: Gen6Reader.Config, battleModules: String?) {
        if (battleModules == null) battleUiSure = false
        if (battleUiAt == 0) battleUiAt = config.battleUi
        if (battleModules != null && !battleUiSure && config.battleUiRoot != 0)
            Gen6Reader.chained(config.battleUiRoot, config.battleUiPath, ::readInt)?.let { battleUiAt = it }
        val now = when {
            battleModules == null -> null
            config.battleUi != 0 -> {
                var ui = Link.readMemory(intArrayOf(battleUiAt, Gen6Reader.battleUiBytes(config)))
                if (!battleUiSure) {
                    if (Gen6Reader.battleUiAtMenu(ui)) battleUiSure = true
                    else findBattleUi(config)?.let { found ->
                        battleUiAt = found
                        battleUiSure = true
                        ui = Link.readMemory(intArrayOf(found, Gen6Reader.battleUiBytes(config)))
                    }
                }
                if (!battleUiSure) ui = null
                val panel = Gen6Reader.commandPanel(ui)
                val out = if (panel != 0) battlers(config, panel, 0) else Out(battle?.players.orEmpty(), battle?.foes.orEmpty(), battle?.asking ?: 0)
                val input = Gen6Reader.battleInput(ui, config.bagUiAt, config.screensAt)
                Gen6Reader.Battle(input, out.players, out.foes, out.asking)
            }
            config.battleMenu != 0 -> {
                val menuAt = Gen6Reader.chained(config.battleMenu, config.battleMenuPath, ::readInt)
                val subAt = Gen6Reader.chained(config.battleSubmenu, config.battleSubmenuPath, ::readInt)
                val bytes = if (menuAt == null || subAt == null) null else Link.readMemory(intArrayOf(menuAt, 1, subAt, 1))
                val input = if (bytes != null && bytes.size >= 2)
                    Gen6Reader.battleInputSm(bytes[0].toInt() and 0xFF, bytes[1].toInt() and 0xFF)
                    else com.pokedaisy.app.companion.data.BATTLE_INPUT_NONE
                val asked = config.battleAskingPath?.let { Gen6Reader.chained(config.battleMenu, it, ::readInt) }?.let(::readInt) ?: 0
                val out = battlers(config, 0, asked)
                Gen6Reader.Battle(input, out.players, out.foes, out.asking)
            }
            else -> null
        }
        val foe = now?.foe
        val key = now?.foes?.map { Triple(it.source, it.species, it.level) }
        var sideChanged = false
        if (foe == null) {
            if (foeSide != null) sideChanged = true
            foeSide = null
            foeKey = null
        } else if (key != foeKey && foe.source != 0) {
            Gen6Reader.foeSide(config, foe, gameMemory)?.let { foeSide = it; foeKey = key; sideChanged = true }
        }
        val players = now?.players.orEmpty()
        val outNow = players.map { it.source }
        if (players.isEmpty()) { if (partyOrder.order.isNotEmpty()) partyOrder.reset() }
        else if (0 !in outNow && outNow != partyOrder.out)
            Gen6Reader.playerList(config, players[0], gameMemory)?.let { partyOrder.update(it, outNow) }
        val ownChanged = readOwn(config, players)
        if (now == battle && !sideChanged && !ownChanged) return
        if (now != null) { moveData; personalData }
        battle = now
        publishBattle()
    }

    private var battleUiAt = 0
    private var battleUiSure = false
    private var battleUiSearchedAt = 0L

    private fun findBattleUi(config: Gen6Reader.Config): Int? {
        val t = now()
        if (t - battleUiSearchedAt < 200) return null // as the app since 1.7.3: Y puts it somewhere new in nearly every battle
        battleUiSearchedAt = t
        val from = config.battleUi - Gen6Reader.BATTLE_UI_SEARCH
        val window = Link.readMemory(intArrayOf(from, 2 * Gen6Reader.BATTLE_UI_SEARCH)) ?: return null
        val size = Gen6Reader.battleMonBytes(config)
        val found = Gen6Reader.battleUiCandidates(window, from).filter { at ->
            val panel = Gen6Reader.commandPanel(window.copyOfRange(at - from, at - from + 4))
            val ptrs = Link.readMemory(intArrayOf(panel + config.panelPlayer, 4, panel + config.panelFoe, 4))
            if (ptrs == null || ptrs.size < 8) return@filter false
            val b = java.nio.ByteBuffer.wrap(ptrs).order(ByteOrder.LITTLE_ENDIAN)
            listOf(b.getInt(0), b.getInt(4)).all { rec ->
                Gen6Reader.inHeap(rec) && Gen6Reader.battleMon(Link.readMemory(intArrayOf(rec, size)), config) != null
            }
        }
        if (found.size != 1) return null
        log("battle controller at 0x%08X (mapped 0x%08X)".format(found[0], config.battleUi))
        return found[0]
    }

    val readsFoe: Boolean = Gen6Reader.configFor(titleId)?.foeRecords == true

    // ---- the battle strip's picks (N3dsSession's battleTaps): the game's own touch-screen buttons pressed ----------
    val battleTaps = com.pokedaisy.app.n3ds.N3dsBattleTaps(
        { battle?.input ?: com.pokedaisy.app.companion.data.BATTLE_INPUT_NONE }, { down, x, y -> Link.touch(down, x, y) },
        com.pokedaisy.app.n3ds.N3dsBattleTaps.forTitle(titleId),
        log = { log(it) },
        second = { battle?.let { b -> b.asking == 1 && b.players.size > 1 && b.input == com.pokedaisy.app.companion.data.BATTLE_INPUT_ACTION_SELECT } == true })
    private val partyOrder = com.pokedaisy.app.n3ds.N3dsPartyOrder()
    val canSwitch: Boolean get() = battleTaps.canSwitch && partyOrder.order.size > 1 &&
        battle?.input.let { it == com.pokedaisy.app.companion.data.BATTLE_INPUT_ACTION_SELECT || it == com.pokedaisy.app.companion.data.BATTLE_INPUT_MOVE_SELECT }
    fun switchTo(personality: Long, slot: Int = -1) {
        val config = config ?: return
        fun isIt(obj: Int) = Gen6Reader.paramMon(config, obj, gameMemory)?.encryptionConstant == personality
        battleTaps.switchTo {
            val order = partyOrder.order
            val own = ownObjects.getOrNull(slot)?.takeIf { it in order && isIt(it) }
            (if (own != null) order.indexOf(own) else order.indexOfFirst(::isIt)).takeIf { it >= 0 && order[it] !in partyOrder.out }
        }
    }
    @Volatile private var foeSide: Gen6Reader.FoeSide? = null
    private var foeKey: List<Triple<Int, Int, Int>>? = null
    @Volatile private var playerId: Pair<Int, Int>? = null
    private val gameMemory = Gen6Reader.Memory { address, n -> Link.readMemory(intArrayOf(address, n))?.takeIf { it.size >= n } }

    private class Out(val players: List<Gen6Reader.BattleMon>, val foes: List<Gen6Reader.BattleMon>, val asking: Int)

    private fun battlers(config: Gen6Reader.Config, base: Int, asked: Int): Out {
        val last = Out(battle?.players.orEmpty(), battle?.foes.orEmpty(), battle?.asking ?: 0)
        val (at, count) = Gen6Reader.battlerWords(config)
        val bytes = Link.readMemory(intArrayOf(base + at, 4 * count)) ?: return last
        if (bytes.size < 4 * count) return last
        val b = java.nio.ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val places = config.battlePlacesPath?.let { Gen6Reader.chained(config.battleMenu, it, ::readInt) }?.let { Link.readMemory(intArrayOf(it, Gen6Reader.BATTLE_PLACES_BYTES)) }
        val records = Gen6Reader.battlerRecords(config, IntArray(count) { b.getInt(4 * it) }, places)
        val all = records.own + records.foes
        if (all.isEmpty()) return last
        val size = Gen6Reader.battleMonBytes(config)
        val recs = Link.readMemory(all.flatMap { listOf(it, size) }.toIntArray()) ?: return last
        if (recs.size < all.size * size) return last
        val mons = all.mapIndexed { i, _ -> Gen6Reader.battleMon(recs.copyOfRange(i * size, (i + 1) * size), config) }
        val lead = mons.firstOrNull() ?: return last
        fun side(from: Int, places: List<Int>) = places.mapIndexedNotNull { i, rec ->
            mons[from + i]?.takeIf { it.battle == lead.battle }?.let { rec to it }
        }
        val own = side(0, records.own)
        val foes = side(records.own.size, records.foes)
        if (records.own.isEmpty() || own.isEmpty()) return last
        recordAt = own.associate { (rec, m) -> m.source to rec }
        val asking = (records.asking.takeIf { it != 0 } ?: asked).let { rec -> own.indexOfFirst { it.first == rec } }
        return Out(own.map { it.second }, foes.map { it.second }, asking.coerceAtLeast(0))
    }

    private fun publishBattle() {
        val view = lastView ?: return
        show(withBattle(view))
    }

    @Volatile private var lastView: SnapshotView? = null
    @Volatile var wildHere: List<com.pokedaisy.app.companion.ui.XyWildRow> = emptyList()
        private set
    private var wildZone = -1
    @Volatile var mapHere: com.pokedaisy.app.companion.ui.XyMapSpot? = null
        private set
    private var mapRead: com.pokedaisy.app.companion.ui.XyMapSpot? = null
    private var wildLanguage = -1
    @Volatile private var text: Gen6Text? = null
    private val moveData by lazy { Gen6Moves.load(rom, layout) }
    private val personalData by lazy { Gen6Personal.load(rom, layout) }
    private val personalInfo by lazy { Gen6Personal.info(rom, layout) }
    private var codeRead: com.pokedaisy.app.n3ds.Gen6Code.Tables? = null
    private val codeTables: com.pokedaisy.app.n3ds.Gen6Code.Tables? get() = codeRead ?: text?.let { t ->
        (runCatching { com.pokedaisy.app.n3ds.Gen6Code.load(rom, layout, t.items.size, Gen6Icons.itemIconCount(rom, layout)) }.getOrNull()
            ?: com.pokedaisy.app.n3ds.Gen6Code.Tables(emptyList(), null)).also { codeRead = it }
    }
    private val itemIcon: (Int) -> String? = { id -> codeTables?.itemIcons?.getOrNull(id)?.let(layout::itemIconAsset) }
    private var bagIds: Set<Int> = emptySet()
    private var machinesSent = false
    private var battleToldUi = false
    private var machineNamesFor: Gen6Text? = null
    private var machineNamesRead: Map<Int, String> = emptyMap()
    private fun machineNames(): Map<Int, String> {
        val t = text ?: return emptyMap()
        if (machineNamesFor !== t) {
            machineNamesRead = codeTables?.machines?.let { N3dsCompanionData.machineMoves(it, t) }.orEmpty()
            machineNamesFor = t
        }
        return machineNamesRead
    }
    private val monIcon: (Int) -> String? = { id -> layout.iconIndex(id, 0, false)?.let(layout::iconAsset) }
    @Volatile private var caughtSet: Set<Int>? = null
    private val heldItemIcon: (Int) -> String? = { id -> codeRead?.itemIcons?.getOrNull(id)?.let(layout::itemIconAsset) }
    private val bossGame = when (titleId) {
        N3dsCart.POKEMON_X_USA, N3dsCart.POKEMON_Y_USA, N3dsCart.POKEMON_X_LEGACY, N3dsCart.POKEMON_Y_LEGACY -> com.pokedaisy.app.n3ds.Gen6Trainers.XY
        N3dsCart.POKEMON_OR_USA, N3dsCart.POKEMON_AS_USA -> com.pokedaisy.app.n3ds.Gen6Trainers.ORAS
        else -> null
    }
    private var bossBadges = -2
    private var bossChampion = false
    private var bossLanguage = -1

    private fun readRepel(config: Gen6Reader.Config): Int? = config.save?.takeIf { it.repel >= 0 }?.let { blocks ->
        Link.readMemory(intArrayOf(config.bag + blocks.repel, 2))?.takeIf { it.size >= 2 }
            ?.let { Gen6Reader.repelSteps((it[0].toInt() and 0xFF) or ((it[1].toInt() and 0xFF) shl 8), blocks) }
    }

    private fun withBattle(view: SnapshotView): SnapshotView {
        val party = N3dsCompanionData.withBattle(view.party, ownNow)
        val b = battle ?: return view.copy(party = party, inBattle = false, battlePlayer = emptyList(), battleOpponent = emptyList(),
            battleInputState = com.pokedaisy.app.companion.data.BATTLE_INPUT_NONE, isTrainerBattle = null, enemyParty = emptyList(), enemyActive = -1, enemyBattlers = emptyList(),
            isDoubleBattle = false, battleActiveBattler = com.pokedaisy.app.companion.data.BATTLE_POS_PLAYER_LEFT)
        val t = text
        val side = foeSide
        fun placeOf(foe: Gen6Reader.BattleMon) = side?.objects?.indexOf(foe.source) ?: -1
        // The team is read when a foe that's out changes; the ones out follow their battle records' HP as the battle goes on.
        val team = side?.let { N3dsCompanionData.mons(it.team, t, moveData, personalData, layout, personalInfo) }.orEmpty()
            .let { read -> b.foes.fold(read) { l, f -> N3dsCompanionData.withActiveHp(l, placeOf(f), f) } }
        // A fainted one of two is out of it until another takes its place.
        fun standing(l: List<Gen6Reader.BattleMon>) = l.filter { it.hp > 0 }.ifEmpty { l.take(1) }
        // (The companion has two places a side: a triple battle's are the first and the one asked, else the second.)
        val players = standing(b.players).let { l -> if (l.size > 2) listOf(l[0], b.player?.takeIf { it in l && it != l[0] } ?: l[1]) else l }
        val foes = standing(b.foes)
        val foePlaces = foes.map(::placeOf)
        val foeRecords = foePlaces.map { i -> side?.team?.getOrNull(i)?.let { Gen6Personal.index(personalInfo, it.species, it.form) } }
        val wild = side?.let { s -> playerId?.let { (tid, sid) -> Gen6Reader.isWild(s.active, tid, sid) } }
        // Each one out, by its place in the battle's party (two of a species and level told apart), else by its looks.
        val outAt = players.map { p -> ownObjects.indexOf(p.source).takeIf { it in party.indices && ownNow[it] != null } }
        return view.copy(
            party = party,
            inBattle = true,
            isDoubleBattle = players.size > 1,
            battleActiveBattler = if (players.size > 1 && players.indexOf(b.player) == 1) com.pokedaisy.app.companion.data.BATTLE_POS_PLAYER_RIGHT
                else com.pokedaisy.app.companion.data.BATTLE_POS_PLAYER_LEFT,
            // The player's battler is one of the party: its record there gives what the battle's own record isn't read
            // for (status, form, nickname, ability, item).
            battlePlayer = players.mapIndexed { n, p ->
                N3dsCompanionData.battleMon(p, t, moveData, personalData, foes, layout, outAt[n]?.let { i -> listOf(party[i]) } ?: party, foeRecords)
            },
            playerBattlers = players.mapIndexed { n, p -> outAt[n] ?: N3dsCompanionData.partyIndexOf(p, party) },
            // The foe's own record gives its battler what the battle's record isn't read for: form, gender, shininess,
            // nature, IVs, ability and item.
            battleOpponent = foes.mapIndexed { n, f -> N3dsCompanionData.battleMon(f, t, moveData, personalData, layout = layout, party = listOfNotNull(team.getOrNull(foePlaces[n]))) },
            battleInputState = b.input,
            // A trainer's whole party for the FOE TEAM strip; a wild battle has none.
            isTrainerBattle = wild?.let { !it },
            enemyParty = if (wild == false) team else emptyList(),
            enemyActive = if (wild == false) foePlaces.firstOrNull() ?: -1 else -1,
            enemyBattlers = if (wild == false) foePlaces else emptyList(),
        )
    }

    private fun sampler() {
        val art = com.pokedaisy.app.companion.data.RomArt.dir(appFiles.toOkioPath()).toFile()
        runCatching { if (Gen6Icons.extractTo(rom, art, layout)) com.pokedaisy.app.companion.data.RomArt.announce() }
            .onFailure { log("icons failed: $it") }
        runCatching { if (Gen6Icons.extractItemsTo(rom, art, layout)) com.pokedaisy.app.companion.data.RomArt.announce() }
            .onFailure { log("item icons failed: $it") }
        val townMap = Gen6TownMap.specFor(layout)
        val townSpots = if (townMap == null) emptyMap() else runCatching {
            if (Gen6TownMap.extractTo(rom, art, layout)) com.pokedaisy.app.companion.data.RomArt.announce()
            Gen6TownMap.spots(rom, layout)
        }.onFailure { log("town map failed: $it") }.getOrDefault(emptyMap())
        val girlPin = townMap?.pinAssetGirl?.takeIf { File(art, it).isFile }
        val smZones = if (layout.family != N3dsLayout.Family.SM) null else runCatching {
            if (SmTownMap.extractTo(rom, art)) com.pokedaisy.app.companion.data.RomArt.announce()
            SmTownMap.zones(rom)
        }.onFailure { log("town map failed: $it") }.getOrNull()
        var smLast: com.pokedaisy.app.companion.ui.XyMapSpot? = null
        var smLastIsland = 0
        var smPlacesIsland = -1
        var smPlacesLanguage = -2
        var textLanguage = -1
        var placesLanguage = -2
        var boxTick = 0
        var dexMarks = 0
        var dexLanguage = -2
        var boxSum = -1L
        var boxLanguage = -2
        var boxesView: com.pokedaisy.app.companion.data.BoxesView? = null
        val zones = Gen6Zones.load(rom, layout)
        readItems()
        if (this.config == null) log("no companion for this game (title ${java.lang.Long.toHexString(titleId)})")
        while (!Link.quit) {
            if (this.config != null) findGame()
            val config = this.config
            if (config != null) {
                val outside = battle == null
                val sample = Link.readMemory(Gen6Reader.ranges(config))?.let { Gen6Reader.read(config, it) }
                if (sample != null) {
                    if (text == null || sample.language != textLanguage) text = Gen6Text.load(rom, sample.language, layout)?.also { t ->
                        textLanguage = sample.language
                        Gen6Text.languageLetter(sample.language)?.let { l -> com.pokedaisy.app.companion.i18n.L10n.applyGameLanguage(l) }
                        val names = t.items
                        com.pokedaisy.app.companion.ui.OwnItemNames.lookup = { id -> names.getOrNull(id) }
                        com.pokedaisy.app.companion.data.itemIconLookup = heldItemIcon
                        val species = t.species
                        com.pokedaisy.app.companion.data.ownSpeciesNames = { id -> species.getOrNull(id)?.takeIf { it.isNotEmpty() } }
                        com.pokedaisy.app.companion.data.monIconLookup = monIcon
                        moveData?.let { com.pokedaisy.app.companion.data.ownMoveFacts = N3dsCompanionData.moveFacts(it, t) }
                        com.pokedaisy.app.companion.data.OwnTypeChart.chart = com.pokedaisy.app.n3ds.Gen6Types.pairs
                        com.pokedaisy.app.companion.data.OwnTypeChart.names = com.pokedaisy.app.n3ds.Gen6Types.names
                    }
                    if (placesLanguage != textLanguage && townSpots.isNotEmpty()) {
                        placesLanguage = textLanguage
                        com.pokedaisy.app.companion.ui.XyMapNow.places = N3dsCompanionData.places(townSpots, zones, text)
                    }
                    if (sample.zone != wildZone || wildLanguage != textLanguage) {
                        wildZone = sample.zone
                        wildLanguage = textLanguage
                        val tables = com.pokedaisy.app.n3ds.Gen6Wild.load(rom, layout)
                        wildHere = N3dsCompanionData.wild(tables?.getOrNull(sample.zone).orEmpty(), text, layout)
                        if (tables != null) { com.pokedaisy.app.companion.ui.XyGuideNow.wild = wildHere; com.pokedaisy.app.companion.ui.XyGuideNow.ready = true }
                        if (townMap != null) mapRead = townSpots[sample.zone]?.let {
                            com.pokedaisy.app.companion.ui.XyMapSpot(townMap.map, townMap.pinAsset, townMap.width, townMap.height, it.x, it.y, it.w, it.h)
                        }
                    }
                    if (smZones != null && config.playerPos != 0) {
                        val island = smZones.island.getOrElse(sample.zone) { 0 }
                        if (island != 0 && smZones.outdoor[sample.zone]) {
                            val posAt = Gen6Reader.chained(config.playerPos, config.playerPosPath, ::readInt)
                            if (posAt != null) Link.readMemory(intArrayOf(posAt, 12))?.takeIf { it.size == 12 }?.let { pos ->
                                val b = java.nio.ByteBuffer.wrap(pos).order(ByteOrder.LITTLE_ENDIAN)
                                val (x, y) = SmTownMap.spot(b.getFloat(0), b.getFloat(8))
                                if (x in 0f..SmTownMap.SIZE.toFloat() && y in 0f..SmTownMap.SIZE.toFloat()) {
                                    smLast = com.pokedaisy.app.companion.ui.XyMapSpot(SmTownMap.asset(island), null, SmTownMap.SIZE, SmTownMap.SIZE, x, y, 10f, 10f)
                                    smLastIsland = island
                                }
                            }
                        }
                        mapRead = if (island != 0 && island == smLastIsland) smLast else null
                        if (mapRead != null && (smPlacesIsland != island || smPlacesLanguage != textLanguage)) {
                            smPlacesIsland = island
                            smPlacesLanguage = textLanguage
                            val names = text
                            com.pokedaisy.app.companion.ui.XyMapNow.places = SmTownMap.places(smZones, island) { z -> Gen6Zones.placeName(zones, names, z) }
                                .map { (name, x, y) -> com.pokedaisy.app.companion.ui.XyMapPlace(name, x, y, 12f, 12f) }
                        }
                    }
                    val trainer = Gen6Reader.trainerRanges(config)?.let { Link.readMemory(it) }?.let { Gen6Reader.readTrainer(config, it) }
                    if (trainer != null) playerId = trainer.trainerId to trainer.secretId
                    if (boxTick++ % 5 == 0) Gen6Reader.boxRanges(config)?.let { Link.readMemory(it) }?.let { raw ->
                        val sum = java.util.zip.CRC32().apply { update(raw) }.value
                        if (sum != boxSum || boxLanguage != textLanguage) {
                            boxSum = sum
                            boxLanguage = textLanguage
                            boxesView = Gen6Reader.readBoxes(raw, personalInfo, config.save ?: Gen6Reader.XY_SAVE)?.let { N3dsCompanionData.boxes(it, text, moveData, personalData, layout, personalInfo) }
                        }
                    }
                    val bossGame = bossGame
                    if (trainer != null && bossGame != null && trainer.badges >= 0 && (trainer.badges != bossBadges || bossLanguage != textLanguage || trainer.champion != bossChampion)) {
                        bossBadges = trainer.badges
                        bossChampion = trainer.champion
                        bossLanguage = textLanguage
                        com.pokedaisy.app.companion.ui.XyGuideNow.bosses = com.pokedaisy.app.n3ds.Gen6Trainers.bosses(rom, bossGame)?.let {
                            N3dsCompanionData.bosses(bossGame.ahead(trainer.badges), it, text, personalData, personalInfo, layout, bossGame, trainer.champion)
                        }.orEmpty()
                    }
                    if (trainer != null) {
                        val marks = java.util.Arrays.hashCode(trainer.seen) * 31 + java.util.Arrays.hashCode(trainer.caught)
                        if (marks != dexMarks || dexLanguage != textLanguage) {
                            dexMarks = marks
                            dexLanguage = textLanguage
                            val rows = N3dsCompanionData.dexRows(trainer, text, personalData, layout, personalInfo)
                            val names = text
                            val detail = { species: Int ->
                                N3dsCompanionData.dexDetail(
                                    species, names, personalInfo, moveData, com.pokedaisy.app.n3ds.Gen6Dex.levelUp(rom, layout), com.pokedaisy.app.n3ds.Gen6Dex.evolutions(rom, layout),
                                    com.pokedaisy.app.n3ds.Gen6Wild.load(rom, layout), { zone -> Gen6Zones.placeName(zones, names, zone) }, layout.family == N3dsLayout.Family.SM,
                                    machines = codeTables?.machines,
                                    metric = dexLanguage != 2,
                                    secondVersion = titleId == N3dsCart.POKEMON_Y_USA || titleId == N3dsCart.POKEMON_Y_LEGACY || titleId == N3dsCart.POKEMON_AS_USA ||
                                        titleId == N3dsCart.POKEMON_MOON_USA || titleId == N3dsCart.POKEMON_ULTRA_MOON,
                                )
                            }
                            caughtSet = trainer.caught.indices.filter { trainer.caught[it] }.toSet()
                            com.pokedaisy.app.companion.ui.XyDexNow.rows = rows
                            com.pokedaisy.app.companion.ui.XyDexNow.detail = detail
                        }
                    }
                    val view = SnapshotView(
                        connected = true,
                        game = N3dsCart.kindOf(titleId),
                        pcBoxes = boxesView,
                        money = trainer?.money,
                        playerGender = trainer?.let { if (it.female) 1 else 0 } ?: -1,
                        trainer = trainer?.let {
                            com.pokedaisy.app.companion.data.TrainerGlance(it.name, it.trainerId, it.hours, it.minutes, it.badges.takeIf { b -> b >= 0 }, it.dexCaught, it.dexSeen)
                        },
                        frameCounter = frames++ * 60,
                        party = N3dsCompanionData.party(sample, text, moveData, personalData, layout, personalInfo),
                        items = N3dsCompanionData.bag(sample, text, itemIcon, machineNames()),
                        location = N3dsCompanionData.location(sample, text, zones),
                        ownCaught = trainer?.let { caughtSet },
                        regionMapSectionId = zones?.getOrNull(sample.zone) ?: -1,
                        repelSteps = readRepel(config),
                    )
                    val ids = sample.bag.map { it.id }.toSet()
                    if (ids != bagIds) { bagIds = ids; com.pokedaisy.app.companion.ui.XyDexNow.bagItems = ids }
                    if (!machinesSent) codeRead?.let { c ->
                        machinesSent = true
                        com.pokedaisy.app.companion.ui.XyDexNow.machineItems = c.machines.indices.map(com.pokedaisy.app.n3ds.Gen6Code::machineItem).toSet()
                    }
                    lastView = view
                    if (!battleToldUi) { battleToldUi = true; com.pokedaisy.app.companion.ui.XyBattleNow.foeRead = readsFoe }
                    val shown = withBattle(view)
                    if (outside && battle == null) ownNow = emptyMap()
                    val spot = mapRead?.let { m -> if (trainer?.female == true && girlPin != null && m.pin == townMap?.pinAsset) m.copy(pin = girlPin) else m }
                    mapHere = spot
                    com.pokedaisy.app.companion.ui.XyMapNow.spot = spot
                    show(shown)
                    if (sample.party.isNotEmpty()) runCatching { tidyBag() }
                }
            }
            try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
        }
    }
}

// ---- the companion's actions on the game: the activity's ItemUse for a 3DS game (its n3ds branches) -----------------

/** The render loop's thread, where every [done] runs (the app's UI thread). */
object Main {
    val queue = ConcurrentLinkedQueue<() -> Unit>()
    fun post(f: () -> Unit) { queue += f }

    /** Java's UI thread (AWT's), as Android's: the screens are made, touched and drawn there, and their own coroutines run
     * there (Dispatchers.Main). Compose sends its state's changes from that thread too: drawn from any other, two of them
     * waited for each other's locks and the bottom screen stood still (SETTINGS, 1.7.2 beta 2). */
    fun <T> ui(f: () -> T): T {
        if (java.awt.EventQueue.isDispatchThread()) return f()
        var out: Result<T>? = null
        java.awt.EventQueue.invokeAndWait { out = runCatching(f) }
        return out!!.getOrThrow()
    }
}

class ThorItemUse(private val session: Session, private val prefs: com.pokedaisy.app.Prefs) : com.pokedaisy.app.companion.ItemUse {
    private fun bag() = session.takeIf { it.bagWorks }
    private fun repel(itemId: Int) = bag()?.repelKnown == true && com.pokedaisy.app.companion.data.GEN4_REPEL_KINDS.any { it.first == itemId }
    private fun use(itemId: Int) = bag()?.canUse(itemId) == true
    private fun tm(itemId: Int) = bag()?.canTeach(itemId) == true
    private fun give(itemId: Int) = bag()?.canHold(itemId) == true
    private fun <T> job(failed: T, done: (T) -> Unit, job: (Session) -> T) {
        val s = bag() ?: return done(failed)
        Thread({
            val out = runCatching { job(s) }.getOrElse { Link.log("3DS bag failed: $it"); failed }
            Main.post { done(out) }
        }, "n3ds-bag").apply { isDaemon = true }.start()
    }
    private val noTargets = com.pokedaisy.app.companion.data.PartyTargets(com.pokedaisy.app.companion.data.ItemUseResult.FAILED)
    private val failed = com.pokedaisy.app.companion.data.ItemUseOutcome(com.pokedaisy.app.companion.data.ItemUseResult.FAILED)

    override fun canUse(itemId: Int) = repel(itemId) || use(itemId) || tm(itemId)
    override fun canGive(itemId: Int) = give(itemId)
    override fun marked(itemId: Int) = repel(itemId) || use(itemId) || tm(itemId) || give(itemId)
    override fun picksMon(itemId: Int) = use(itemId) || tm(itemId)
    override fun picksMove(itemId: Int) = bag()?.picksMove(itemId) == true || tm(itemId)
    override fun canHatch() = prefs.quickHatch && bag() != null
    override fun hatch(slot: Int, personality: Long, done: (com.pokedaisy.app.companion.data.HatchResult) -> Unit) =
        job(com.pokedaisy.app.companion.data.HatchResult.FAILED, done) { it.hatch(slot, personality) }
    override fun use(itemId: Int, done: (com.pokedaisy.app.companion.data.ItemUseOutcome) -> Unit) {
        if (repel(itemId)) return job(failed, done) { s -> s.useRepel(itemId, com.pokedaisy.app.companion.data.GEN4_REPEL_KINDS.first { it.first == itemId }.second) }
        done(failed)
    }
    override fun targets(itemId: Int, give: Boolean, done: (com.pokedaisy.app.companion.data.PartyTargets) -> Unit) =
        job(noTargets, done) { if (!give && it.canTeach(itemId)) it.teachTargets(itemId) else it.itemTargets(itemId, give) }
    override fun useOn(itemId: Int, target: com.pokedaisy.app.companion.data.PartyTarget, moveIndex: Int, done: (com.pokedaisy.app.companion.data.ItemUseOutcome) -> Unit) =
        job(failed, done) { if (it.canTeach(itemId)) it.teach(itemId, target, moveIndex) else it.useItem(itemId, target, moveIndex) }
    override fun give(itemId: Int, target: com.pokedaisy.app.companion.data.PartyTarget, done: (com.pokedaisy.app.companion.data.ItemUseOutcome) -> Unit) =
        job(failed, done) { it.giveItem(itemId, target) }
    override fun canTake() = bag() != null
    override fun heldItems(done: (com.pokedaisy.app.companion.data.PartyTargets) -> Unit) = job(noTargets, done) { it.heldItems() }
    override fun take(target: com.pokedaisy.app.companion.data.PartyTarget, done: (com.pokedaisy.app.companion.data.ItemUseOutcome) -> Unit) =
        job(failed, done) { it.takeItem(target) }
    override fun relearnable(mon: com.pokedaisy.app.companion.data.MonView): List<Int>? = bag()?.relearnable(mon)
    override val nicknameMax get() = N3dsParty.NAME_MAX
    override fun relearnsHere() = true
    override fun nicknamesHere() = true
    override fun centerNicknameTo(slot: Int, personality: Long, name: String, speciesName: String, done: (com.pokedaisy.app.companion.data.CenterResult) -> Unit) =
        job(com.pokedaisy.app.companion.data.CenterResult.FAILED, done) { it.nickname(slot, personality, name, speciesName) }
    override fun forgettable(moveId: Int) = !session.isHmMove(moveId)
    override fun centerRelearnMove(slot: Int, personality: Long, move: Int, forgetIndex: Int, done: (com.pokedaisy.app.companion.data.CenterResult) -> Unit) =
        job(com.pokedaisy.app.companion.data.CenterResult.FAILED, done) { it.relearn(slot, personality, move, forgetIndex) }
    override fun canReorderMoves() = bag() != null && !session.snapshot.inBattle
    override fun reorderMoves(slot: Int, personality: Long, from: Int, to: Int, done: (com.pokedaisy.app.companion.data.MoveOrderResult) -> Unit) =
        job(com.pokedaisy.app.companion.data.MoveOrderResult.FAILED, done) { it.reorderMoves(slot, personality, from, to) }
    override fun canReorderParty() = bag() != null
    override fun reorderParty(a: Int, b: Int, done: (com.pokedaisy.app.companion.data.PartySwapResult) -> Unit) {
        val now = session.snapshot.party
        val x = now.getOrNull(a)?.personality
        val y = now.getOrNull(b)?.personality
        if (x == null || y == null) return done(com.pokedaisy.app.companion.data.PartySwapResult.FAILED)
        job(com.pokedaisy.app.companion.data.PartySwapResult.FAILED, done) { it.swapParty(a, x, b, y) }
    }
    override fun center() = if (bag() != null) com.pokedaisy.app.companion.CenterSupport(heal = true, nickname = true, forget = true, relearn = true) else null
    override fun centerHeal(done: (com.pokedaisy.app.companion.data.CenterResult) -> Unit) =
        job(com.pokedaisy.app.companion.data.CenterResult.FAILED, done) { it.heal() }
    override fun centerForget(slot: Int, personality: Long, moveIndex: Int, move: Int, done: (com.pokedaisy.app.companion.data.CenterResult) -> Unit) =
        job(com.pokedaisy.app.companion.data.CenterResult.FAILED, done) { it.forget(slot, personality, moveIndex, move) }
}

// ---- SHINY ALERT, SHINY HUNT, SPOILERS, NUZLOCKE and BOSS RETRY: GameRuntime's startExternal / observeExternal and the
// activity's n3dsObserve, for this game (kept under its title id, as the app keeps a 3DS game's) ----------------------

class Trackers(private val prefs: com.pokedaisy.app.Prefs, private val session: Session, titleId: Long, private val scratch: File) {
    private val key = "%016x".format(titleId)
    val shinyAlert = com.pokedaisy.app.companion.GameShinyAlert(prefs)
    val battleRetry = com.pokedaisy.app.companion.GameBattleRetry(prefs)
    private val nuzlockeGame: Int = com.pokedaisy.app.companion.Nuzlocke.start(prefs, key)
    private val huntGame: Int? = if (com.pokedaisy.app.companion.FlaggedFeatures.shinyHunt) com.pokedaisy.app.companion.ShinyHunts.start(prefs, key) else null
    private val spoilerGame: Int? = if (com.pokedaisy.app.companion.FlaggedFeatures.spoilerFree) com.pokedaisy.app.companion.Spoilers.start(prefs, key) else null
    private val retryFile = File(scratch, "retry-$key.state")

    init {
        battleRetry.reset()
        shinyAlert.start(key)
    }

    val nuzlockeSupported get() = session.snapshot.let { !it.unsupported && com.pokedaisy.app.companion.Nuzlocke.supports(it.game) } && session.readsFoe

    /** n3dsObserve: on each snapshot. */
    fun observe(snapshot: SnapshotView) {
        val reads = session.readsFoe
        if (reads && snapshot.inBattle && snapshot.isTrainerBattle == null) return
        if (huntGame != null) com.pokedaisy.app.companion.ShinyHunts.gameOdds = 4096
        val hunted = huntGame?.let { com.pokedaisy.app.companion.ShinyHunts.onSample(it, snapshot, reads) }
        hunted?.let { found -> Link.notice(found.message()) }
        spoilerGame?.let { com.pokedaisy.app.companion.Spoilers.onSample(it, snapshot) }
        shinyAlert.observe(snapshot, reads)?.let { alert ->
            if (huntGame != null) com.pokedaisy.app.companion.ShinyHunts.shinyShown(snapshot.inBattle)
            if (hunted == null && com.pokedaisy.app.companion.ShinyHunts.active == null) Link.notice(alert.message())
        }
        val notices = com.pokedaisy.app.companion.Nuzlocke.onSample(nuzlockeGame, snapshot)
        if (notices.isNotEmpty()) Link.notice(notices.joinToString("\n"))
        if (reads) battleRetry.observe(snapshot, true) { captureRetry() }
    }

    /** n3dsCaptureRetry: the state at a trainer battle's start, saved by the frontend (the last one's file goes first). */
    private fun captureRetry(): Boolean {
        retryFile.parentFile?.mkdirs()
        retryFile.delete()
        Thread({ if (!Link.state(true, retryFile.absolutePath)) retryFile.delete() }, "retry-save").apply { isDaemon = true }.start()
        return true
    }

    /** answerBattleRetry / n3dsLoadRetry. */
    fun answer(retry: Boolean) {
        if (!battleRetry.answer(retry)) return
        Thread({
            val ok = retryFile.isFile && Link.state(false, retryFile.absolutePath)
            if (!ok) Link.notice(com.pokedaisy.app.companion.i18n.tr("Can't go back to that battle"))
        }, "retry-load").apply { isDaemon = true }.start()
    }

    /** externalStateLoaded: a state was loaded (the player's or RETRY's). */
    fun stateLoaded() {
        huntGame?.let(com.pokedaisy.app.companion.ShinyHunts::stateLoaded)
        battleRetry.reset()
    }
}

/** The STATES tab: the frontend's state (slot 0, the one its hotkeys and menu use) and nine more beside it, each with
 * the top screen's picture at its save (<state>.png). */
class ThorSlots(private val base: String?) : com.pokedaisy.app.companion.StateSlots {
    private fun file(i: Int) = base?.let { File(if (i == 0) it else "$it.$i") }
    override fun list() = (0..9).map { i ->
        val f = file(i)
        val thumb = f?.let { File(it.path + ".png") }?.takeIf { it.isFile }
        com.pokedaisy.app.companion.StateSlots.Slot(i, f?.isFile == true, f?.lastModified() ?: 0L, thumb?.path, thumb?.lastModified() ?: 0L)
    }
    override val currentIndex get() = 0
    override fun requestSave(index: Int) = Link.slot(0, index)
    override fun requestLoad(index: Int) = Link.slot(1, index)
    override fun requestDelete(index: Int) = Link.slot(2, index)
    override fun requestUndoSave() = Link.slot(3, 0)
    override fun requestUndoLoad() = Link.slot(4, 0)
}

/** The activity's battleInput for a 3DS game: the game's own buttons pressed (N3dsBattleTaps). */
class ThorBattleInput(private val session: Session) : com.pokedaisy.app.companion.BattleInput {
    override val busy get() = session.battleTaps.busy
    override fun selectAction(actionIndex: Int) { session.battleTaps.selectAction(actionIndex) }
    override fun selectMove(moveIndex: Int) { session.battleTaps.selectMove(moveIndex) }
    override fun back() { session.battleTaps.back() }
    override val canSwitch get() = session.canSwitch
    override fun switchTo(personality: Long) = switchTo(personality, -1)
    override fun switchTo(personality: Long, slot: Int) { session.switchTo(personality, slot) }
}

// ---- the companion's settings, kept like the app's (its Prefs over a file of our own) ----------------------------------

class FileStore(private val file: File) : com.pokedaisy.app.companion.PreferenceStore {
    private val values: MutableMap<String, Any?> = load()

    private fun load(): MutableMap<String, Any?> = runCatching {
        val o = org.json.JSONObject(file.readText())
        o.keys().asSequence().associateWith<String, Any?> { k ->
            val v = o.get(k)
            when (v) {
                is org.json.JSONObject -> when (v.optString("t")) {
                    "l" -> v.getLong("v"); "f" -> v.getDouble("v").toFloat(); "i" -> v.getInt("v")
                    "b" -> v.getBoolean("v"); else -> v.optString("v", null)
                }
                else -> null
            }
        }.toMutableMap()
    }.getOrDefault(mutableMapOf())

    override fun keys() = synchronized(values) { values.keys.toSet() }
    override fun contains(key: String) = synchronized(values) { values.containsKey(key) }
    override fun getBoolean(key: String, default: Boolean) = synchronized(values) { values[key] as? Boolean ?: default }
    override fun getInt(key: String, default: Int) = synchronized(values) { values[key] as? Int ?: default }
    override fun getLong(key: String, default: Long) = synchronized(values) { (values[key] as? Number)?.toLong() ?: default }
    override fun getFloat(key: String, default: Float) = synchronized(values) { (values[key] as? Number)?.toFloat() ?: default }
    override fun getString(key: String, default: String?) = synchronized(values) { values[key] as? String ?: default }
    override fun write(values: Map<String, Any?>) {
        synchronized(this.values) {
            for ((k, v) in values) if (v == null) this.values.remove(k) else this.values[k] = v
            val o = org.json.JSONObject()
            for ((k, v) in this.values) o.put(k, org.json.JSONObject().apply {
                when (v) {
                    is Boolean -> { put("t", "b"); put("v", v) }
                    is Int -> { put("t", "i"); put("v", v) }
                    is Long -> { put("t", "l"); put("v", v) }
                    is Float -> { put("t", "f"); put("v", v.toDouble()) }
                    else -> { put("t", "s"); put("v", v.toString()) }
                }
            })
            runCatching { // whole or not at all: the companion can be ended at any moment
                file.parentFile?.mkdirs()
                val next = File(file.path + ".new")
                next.writeText(o.toString())
                java.nio.file.Files.move(next.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            }
        }
    }
}

class ThorSettings(private val prefs: com.pokedaisy.app.Prefs, private val rom: File, private val session: Session, private val trackers: Trackers) :
    com.pokedaisy.app.companion.CompanionSettings,
    com.pokedaisy.app.companion.StoredCompanionSettings by com.pokedaisy.app.companion.PrefsCompanionSettings(prefs) {
    override val gameName get() = rom.nameWithoutExtension
    override val romFileName get() = rom.name
    override fun gbaControlBindings(): Map<com.pokedaisy.app.GbaControls.Btn, List<String>> = emptyMap()
    override fun setGbaControlBinding(btn: com.pokedaisy.app.GbaControls.Btn, keyName: String) {}
    override fun hotkeyBindings(): Map<com.pokedaisy.app.Hotkeys.Action, List<String>> = emptyMap()
    override fun setHotkeyBinding(action: com.pokedaisy.app.Hotkeys.Action, keyNames: List<String>?, takeFrom: List<com.pokedaisy.app.Hotkeys.Action>) {}
    override fun restartGame() {}
    override fun closeGame() {}
    // The activity's for a 3DS game.
    override val wildEncountersSupported get() = session.wildSupported
    override val quickHatchSupported get() = true
    // The rows the app hides for a 3DS game (its N3DS_ABSENT_ROWS).
    override val notInThisGame get() = ABSENT_ROWS
    override val repelRefill get() = prefs.repelRefill
    override fun setRepelRefill(on: Boolean) { prefs.repelRefill = on }
    override val repelRefillSupported get() = session.repelKnown
    override val shinyAlert get() = prefs.shinyAlert
    override fun setShinyAlert(on: Boolean) { trackers.shinyAlert.set(on) }
    override val shinyHuntCount get() = trackers.shinyAlert.count
    override val shinyAlertSupported get() = session.readsFoe
    override val battleRetryAsking get() = trackers.battleRetry.asking
    override val battleRetry get() = prefs.battleRetry
    override fun setBattleRetry(on: Boolean) { trackers.battleRetry.set(on) }
    override fun answerBattleRetry(retry: Boolean) { trackers.answer(retry) }
    override val nuzlockeSupported get() = trackers.nuzlockeSupported
    override val nuzlocke get() = com.pokedaisy.app.companion.Nuzlocke.on
    override fun setNuzlocke(on: Boolean) { com.pokedaisy.app.companion.Nuzlocke.setOn(on) }
}

private val ABSENT_ROWS = setOf(
    com.pokedaisy.app.companion.SharedSetting.REWIND, com.pokedaisy.app.companion.SharedSetting.CHEATS, com.pokedaisy.app.companion.SharedSetting.FF_MUSIC,
    com.pokedaisy.app.companion.SharedSetting.SHADERS, com.pokedaisy.app.companion.SharedSetting.FILTER, com.pokedaisy.app.companion.SharedSetting.GRID,
    com.pokedaisy.app.companion.SharedSetting.GBA_COLORS, com.pokedaisy.app.companion.SharedSetting.UNLIT_SCREEN,
    com.pokedaisy.app.companion.SharedSetting.SMOOTHING, com.pokedaisy.app.companion.SharedSetting.OVERLAY,
)

// ---- the bottom screen --------------------------------------------------------------------------------------------------

class Frames(path: String, val w: Int, val h: Int) {
    private val buf: java.nio.ByteBuffer = RandomAccessFile(path, "rw").use { f ->
        val size = 64L + 2L * w * h * 4
        f.setLength(size)
        f.channel.map(FileChannel.MapMode.READ_WRITE, 0, size)
    }.order(ByteOrder.LITTLE_ENDIAN)
    private var seq = 0
    private var which = 0

    fun put(pixels: ByteArray, game: androidx.compose.ui.geometry.Rect?, showGame: Boolean) {
        which = which xor 1
        buf.position(64 + which * w * h * 4)
        buf.put(pixels, 0, minOf(pixels.size, w * h * 4))
        buf.putInt(4, which)
        buf.putInt(8, w); buf.putInt(12, h)
        buf.putInt(16, game?.left?.toInt() ?: 0); buf.putInt(20, game?.top?.toInt() ?: 0)
        buf.putInt(24, game?.width?.toInt() ?: 0); buf.putInt(28, game?.height?.toInt() ?: 0)
        buf.putInt(32, if (showGame) 1 else 0)
        buf.putInt(0, ++seq)
    }
}

/** CI's check (no game, no frontend): the bottom screen with the preview's party, as PNGs in [dir]. */
fun shots(dir: File) {
    render.installPreviewHosts()
    dir.mkdirs()
    val snap = render.snapshot().copy(game = com.pokedaisy.app.companion.data.GameKind.POKEMON_X)
    for ((name, companion, tab) in listOf(Triple("game-screen", false, ""), Triple("party", true, "PARTY"), Triple("items", true, "ITEMS"), Triple("home", true, ""))) {
        val scene = ImageComposeScene(1240, 1080, Density(2.625f)) {
            com.pokedaisy.app.DsTouchPane(
                showCompanion = companion, onSwitch = {},
                companion = { com.pokedaisy.app.companion.ui.CompanionScreen(snap, null, null, null, initialTab = tab) },
                screen = { m -> Box(m.fillMaxSize().background(Color(0xFF305080))) },
            )
        }
        var image = scene.render(0)
        for (i in 1..60) image = scene.render(i * 16_000_000L)
        Thread.sleep(300)
        image = scene.render(2_000_000_000L)
        File(dir, "$name.png").writeBytes(image.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.bytes)
        println("wrote $name.png")
        scene.close()
    }
}

/** The bottom screen of one game: the app's DsTouchPane with its CompanionScreen, drawn and touched. */
class Stage(val session: Session, prefs: com.pokedaisy.app.Prefs, rom: File, titleId: Long, val w: Int, val h: Int, statePath: String?) {
    val trackers = Trackers(prefs, session, titleId, File(System.getProperty("scratch")))
    private val settings = ThorSettings(prefs, rom, session, trackers)
    private val battleInput = ThorBattleInput(session)
    private val slots = ThorSlots(statePath)
    private val itemUse = ThorItemUse(session, prefs)
    // The Thor's bottom screen as the app draws it there: 1240 x 1080 at 2.625.
    private val density = Density(2.625f * w / 1240f)
    var showCompanion by mutableStateOf(prefs.dsBottomCompanion)
    var gameRect: androidx.compose.ui.geometry.Rect? = null
        private set
    private val content: @Composable () -> Unit = {
        val back = androidx.compose.runtime.remember { com.pokedaisy.app.companion.ui.CompanionBack() }
        com.pokedaisy.app.DsTouchPane(
            showCompanion = showCompanion,
            onSwitch = { on -> showCompanion = on; prefs.dsBottomCompanion = on },
            companion = {
                com.pokedaisy.app.companion.ui.CompanionScreen(session.snapshot, slots, settings, battleInput, back = back, itemUse = itemUse)
            },
            screen = { m -> Box(m.fillMaxSize().background(Color.Black).onGloballyPositioned { gameRect = it.boundsInRoot() }) },
        )
    }
    private fun open() = ImageComposeScene(w, h, density, kotlinx.coroutines.Dispatchers.Main, content)
    private var scene = open()
    private val bitmap = Bitmap().apply { allocPixels(ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)) }
    private val start = System.nanoTime()

    val invalid get() = scene.hasInvalidations()
    fun pointer(action: Int, x: Float, y: Float) = scene.sendPointerEvent(
        when (action) { 0 -> PointerEventType.Press; 1 -> PointerEventType.Move; else -> PointerEventType.Release }, Offset(x, y),
        type = androidx.compose.ui.input.pointer.PointerType.Touch) // a finger: a mouse's drag doesn't scroll a list
    fun draw(): org.jetbrains.skia.Image = scene.render(System.nanoTime() - start)
    fun pixels(): ByteArray { draw().readPixels(bitmap, 0, 0); return bitmap.readPixels() ?: ByteArray(0) }
    /** A page that failed takes its scene with it: a new one, on the companion's first page. */
    fun reopen() { runCatching { scene.close() }; scene = open() }
    fun close() = scene.close()
}

/** The render loop's heartbeat: a loop that stands still is written to the log with where it stands, and ended after a
 * minute, for the frontend to start the companion again (n3ds_host.c). */
class Heart(private val limitMs: Long, private val say: (String) -> Unit, private val end: () -> Unit) {
    @Volatile private var beats = 0L
    fun beat() { beats++ }
    init {
        Thread({
            var told = false
            var seen = -1L
            var still = 0L // counted in this thread's own half seconds: a Thor that slept, or a busy one, isn't a loop that hangs
            while (true) {
                Thread.sleep(500)
                if (beats != seen || Link.busy) { seen = beats; still = 0; told = false; continue }
                still += 500
                if (still < 5000) continue
                if (!told) {
                    told = true
                    // Every thread in the screens' code: what it's in.
                    for ((t, at) in Thread.getAllStackTraces()) if (t !== Thread.currentThread() && at.any { "compose" in it.className || "pokedaisy" in it.className || it.className.startsWith("thor.") })
                        say("the companion stands still: ${t.name} ${t.state}: " + at.take(90).joinToString("\n    at "))
                }
                if (still > limitMs) end()
            }
        }, "heart").apply { isDaemon = true }.start()
    }
}

fun trace(e: Throwable): String = java.io.StringWriter().also { e.printStackTrace(java.io.PrintWriter(it)) }.toString().take(6000)

/** CI's check (no game, no frontend), on the Java the AppImage ships and with its flags: every tab of the companion opened by
 * a finger, SETTINGS scrolled and each of its rows tapped. Anything thrown or standing still fails it. */
fun taps(dir: File): Int {
    render.installPreviewHosts()
    dir.mkdirs()
    Link.quit = true // no frontend: every read answers nothing at once
    var bad = 0
    val prefs = com.pokedaisy.app.Prefs(FileStore(File(System.getProperty("scratch"), "taps-prefs.json").also { it.delete() }))
    prefs.dsBottomCompanion = true
    val rom = File("Test game.3ds")
    val session = Session(rom, N3dsCart.POKEMON_X_USA, File(System.getProperty("scratch")))
    val stage = Main.ui { Stage(session, prefs, rom, N3dsCart.POKEMON_X_USA, 1240, 1080, File(dir, "x.state").path) }
    var doing = "start"
    val heart = Heart(30000L, { println("FAIL ($doing): $it") }, { println("FAIL: stood still at $doing"); Runtime.getRuntime().halt(4) })
    fun step(what: String, body: () -> Unit) {
        doing = what
        try { body() } catch (e: Throwable) {
            bad++
            println("FAIL ($what): " + trace(e))
            Main.ui { stage.reopen() }
        }
        heart.beat()
    }
    fun run(ms: Long) {
        val until = System.currentTimeMillis() + ms
        do { Main.ui { while (true) (Main.queue.poll() ?: break)(); if (stage.invalid) stage.pixels() }; heart.beat(); Thread.sleep(16) } while (System.currentTimeMillis() < until)
    }
    fun touch(action: Int, x: Float, y: Float) = Main.ui { stage.pointer(action, x, y) }
    fun tap(x: Float, y: Float) { touch(0, x, y); run(60); touch(2, x, y); run(350) }
    fun drag(x: Float, from: Float, to: Float) {
        touch(0, x, from)
        for (i in 1..12) { touch(1, x, from + (to - from) * i / 12); run(16) }
        run(60); touch(2, x, to); run(120)
    }
    val pictures = System.getProperty("pictures") != "no"
    fun shot(name: String) = if (!pictures) Unit else step("picture $name") {
        File(dir, "tap-$name.png").writeBytes(Main.ui { stage.draw() }.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.bytes)
    }
    val party = render.snapshot().copy(game = com.pokedaisy.app.companion.data.GameKind.POKEMON_X)
    for ((name, snap) in listOf("empty" to session.snapshot, "game" to party)) {
        step("$name: shown") { session.preview(snap); run(800) }
        shot("$name-0")
        // Along the tab bar, the gear at its end.
        for (x in listOf(80f, 240f, 400f, 560f, 720f, 880f, 1040f, 1190f)) for (y in listOf(880f)) step("$name: tab bar at $x,$y") { tap(x, y) }
        shot("$name-gear")
        val t0 = System.nanoTime()
        step("$name: five redraws") { for (i in 1..5) Main.ui { stage.pixels() } }
        println("$name: a picture of this page takes ${(System.nanoTime() - t0) / 5_000_000} ms")
        if (name == "game") step("a swipe scrolls") {
            tap(1170f, 880f); run(300)
            val before = Main.ui { stage.pixels() }.copyOf()
            for (i in 1..4) drag(640f, 740f, 180f)
            run(600)
            val after = Main.ui { stage.pixels() }
            val changed = (0 until after.size step 4).count { before[it] != after[it] || before[it + 1] != after[it + 1] }
            println("a swipe changed $changed of ${after.size / 4} pixels")
            check(changed > 60000) { "SETTINGS' list didn't move under a finger" }
        }
        // Each row on SETTINGS' own list, opened anew and scrolled down to.
        if (name == "game") for (page in 0..11) for (row in 0..4) {
            step("$name: gear before page $page row $row") {
                Main.ui { stage.reopen() }; run(120); tap(1170f, 880f); for (i in 1..page) drag(640f, 740f, 180f); run(250)
            }
            if (row == 0) shot("$name-${'a' + page}")
            step("$name: settings page $page row $row") { tap(640f, 170f + row * 130f); run(200) }
            shot("$name-${'a' + page}-$row")
            // Whatever that opened: two of its rows, and a swipe.
            step("$name: settings page $page row $row, inside") { tap(640f, 300f); tap(640f, 560f); drag(640f, 700f, 300f) }
        }
        shot("$name-end")
    }
    println("taps: $bad failed")
    return bad
}

fun main(args: Array<String>) {
    if (args.firstOrNull() == "--shots") { shots(File(args.getOrElse(1) { "shots" })); System.exit(0) }
    if (args.firstOrNull() == "--taps") System.exit(if (taps(File(args.getOrElse(1) { "shots" })) == 0) 0 else 3)
    // args: the cart, its title id (hex), the shared file for the pictures, the bottom screen's width and height
    val rom = File(args[0])
    val titleId = java.lang.Long.parseUnsignedLong(args[1], 16)
    val w = args.getOrNull(3)?.toIntOrNull() ?: 1240
    val h = args.getOrNull(4)?.toIntOrNull() ?: 1080
    // Whatever a thread of the screens' own dies of is in the log.
    Thread.setDefaultUncaughtExceptionHandler { t, e -> runCatching { Link.log("${t.name} failed: ${trace(e)}") } }
    // The release's feature batches, all on in 1.7.0 (FeatureFlags.applyBatches: every FEATURE_* default true).
    render.installPreviewHosts()
    Link.start()
    val appFiles = android.content.Context().filesDir
    val prefs = com.pokedaisy.app.Prefs(FileStore(File(System.getProperty("scratch"), "companion-prefs.json")))
    val session = Session(rom, titleId, appFiles)
    session.wantsWild = { prefs.wildEncounters > 0 }
    session.wantsRefill = { prefs.repelRefill }
    Link.onX = { session.xPressedAt = System.currentTimeMillis() }
    val stage = Main.ui { Stage(session, prefs, rom, titleId, w, h, System.getenv("POKEDAISY_STATE")?.takeIf { it.isNotEmpty() }) }
    session.observe = { v -> Main.post { stage.trackers.observe(v) } }
    Link.onStateLoaded = { session.stateLoaded(); Main.post { stage.trackers.stateLoaded() } }
    session.start()
    val frames = Frames(args[2], w, h)
    val heart = Heart(60000L, { Link.log(it) }, { Link.log("started again"); Runtime.getRuntime().halt(4) })
    var lastShowGame: Boolean? = null
    var failed = 0
    while (!Link.quit) {
        heart.beat()
        try { Main.ui {
            var input = false
            while (true) { val f = Main.queue.poll() ?: break; runCatching(f).onFailure { Link.log("a job failed: ${trace(it)}") }; input = true }
            while (true) {
                val (action, x, y) = Link.pointers.poll() ?: break
                stage.pointer(action, x, y)
                input = true
            }
            val showGame = !stage.showCompanion
            if (input || stage.invalid || showGame != lastShowGame) {
                frames.put(stage.pixels(), stage.gameRect, showGame)
                lastShowGame = showGame
                Link.frame()
            }
        } } catch (e: Throwable) { // a page that fails doesn't take the bottom screen with it
            if (failed < 5 || failed % 100 == 0) Link.log("a page failed ($failed): ${trace(e)}")
            // Again and again: the game's screen, whose COMPANION button tries the companion anew. Never without either.
            if (++failed % 5 == 0) runCatching { Main.ui { stage.showCompanion = false } }
            Thread.sleep(minOf(2000L, 50L * failed))
            Link.pointers.clear()
            runCatching { Main.ui { stage.reopen() } }.onFailure { Runtime.getRuntime().halt(5) }
            lastShowGame = null
        }
        Thread.sleep(if (stage.showCompanion) 33L else 50L)
    }
    System.exit(0)
}
