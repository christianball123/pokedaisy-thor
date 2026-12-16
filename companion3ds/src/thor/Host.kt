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
 *   stdin  <- frontend: 'D' id len bytes        a read's answer (len 0xFFFFFFFF: none)
 *                       'P' action x y          a finger on the bottom screen (0 down, 1 move, 2 up; its pixels)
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
    private val out = DataOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(java.io.FileDescriptor.out), 1 shl 16))
    private val ids = AtomicInteger(1)
    private val waiting = ConcurrentHashMap<Int, CompletableFuture<ByteArray?>>()
    val pointers = ConcurrentLinkedQueue<Triple<Int, Float, Float>>()
    @Volatile var quit = false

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
                        'Q' -> break
                    }
                }
            } catch (_: Exception) {}
            quit = true
            waiting.values.forEach { it.complete(null) }
        }, "link-in").apply { isDaemon = true }.start()
    }

    private fun ask(write: (Int) -> Unit): ByteArray? {
        if (quit) return null
        val id = ids.getAndIncrement()
        val f = CompletableFuture<ByteArray?>()
        waiting[id] = f
        synchronized(out) { write(id); out.flush() }
        return try { f.get(2, TimeUnit.SECONDS) } catch (_: Exception) { waiting.remove(id); null }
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
    private var frames = 0L
    private fun log(s: String) = Link.log(s)
    private fun now() = System.currentTimeMillis()

    fun start() {
        Thread(::sampler, "sampler").apply { isDaemon = true }.start()
        Thread(::scenes, "scenes").apply { isDaemon = true }.start()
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

    // The scene thread's battle part (the field picture, the HUD's hold and ZOOM are the frontend's).
    private fun scenes() {
        while (!Link.quit) {
            val config = config
            if (config != null && config.staticModule != 0) {
                val modules = Link.modules(config.staticModule)
                if (modules != null) readBattle(config, if (modules.split('\n').contains(config.battleModule)) modules else null)
            }
            try { Thread.sleep(100) } catch (_: InterruptedException) { break }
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
        val ownChanged = readOwn(config, now?.players.orEmpty())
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
        if (t - battleUiSearchedAt < 1000) return null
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
        snapshot = withBattle(view)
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
                    snapshot = shown
                }
            }
            try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
        }
    }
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
            runCatching { file.parentFile?.mkdirs(); file.writeText(o.toString()) }
        }
    }
}

class ThorSettings(prefs: com.pokedaisy.app.Prefs, private val rom: File) :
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
}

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

fun main(args: Array<String>) {
    if (args.firstOrNull() == "--shots") { shots(File(args.getOrElse(1) { "shots" })); System.exit(0) }
    // args: the cart, its title id (hex), the shared file for the pictures, the bottom screen's width and height
    val rom = File(args[0])
    val titleId = java.lang.Long.parseUnsignedLong(args[1], 16)
    val w = args.getOrNull(3)?.toIntOrNull() ?: 1240
    val h = args.getOrNull(4)?.toIntOrNull() ?: 1080
    // The release's feature batches, all on in 1.7.0 (FeatureFlags.applyBatches: every FEATURE_* default true).
    render.installPreviewHosts()
    Link.start()
    val appFiles = android.content.Context().filesDir
    val prefs = com.pokedaisy.app.Prefs(FileStore(File(System.getProperty("scratch"), "companion-prefs.json")))
    val settings = ThorSettings(prefs, rom)
    val session = Session(rom, titleId, appFiles).also { it.start() }
    val frames = Frames(args[2], w, h)
    // The Thor's bottom screen as the app draws it there: 1240 x 1080 at 2.625.
    val density = Density(2.625f * w / 1240f)
    var showCompanion by mutableStateOf(prefs.dsBottomCompanion)
    var gameRect: androidx.compose.ui.geometry.Rect? = null
    val back = com.pokedaisy.app.companion.ui.CompanionBack()
    val content: @Composable () -> Unit = {
        com.pokedaisy.app.DsTouchPane(
            showCompanion = showCompanion,
            onSwitch = { on -> showCompanion = on; prefs.dsBottomCompanion = on },
            companion = {
                com.pokedaisy.app.companion.ui.CompanionScreen(session.snapshot, null, settings, null, back = back)
            },
            screen = { m -> Box(m.fillMaxSize().background(Color.Black).onGloballyPositioned { gameRect = it.boundsInRoot() }) },
        )
    }
    val scene = ImageComposeScene(w, h, density, content = content)
    val bitmap = Bitmap().apply { allocPixels(ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)) }
    var lastShowGame: Boolean? = null
    val start = System.nanoTime()
    while (!Link.quit) {
        var input = false
        while (true) {
            val (action, x, y) = Link.pointers.poll() ?: break
            val type = when (action) { 0 -> PointerEventType.Press; 1 -> PointerEventType.Move; else -> PointerEventType.Release }
            scene.sendPointerEvent(type, Offset(x, y))
            input = true
        }
        val showGame = !showCompanion
        if (input || scene.hasInvalidations() || showGame != lastShowGame) {
            val image = scene.render(System.nanoTime() - start)
            image.readPixels(bitmap, 0, 0)
            frames.put(bitmap.readPixels() ?: ByteArray(0), gameRect, showGame)
            lastShowGame = showGame
            Link.frame()
        }
        Thread.sleep(if (showGame) 50L else 33L)
    }
    scene.close()
    System.exit(0)
}
