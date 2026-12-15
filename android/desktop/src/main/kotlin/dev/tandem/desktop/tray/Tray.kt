package dev.tandem.desktop.tray

import dev.tandem.desktop.ui.PortalTheme
import dev.tandem.desktop.ui.SystemTheme
import java.util.concurrent.atomic.AtomicInteger
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.Tuple
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant

// The D-Bus side of the tray, kept thin: everything it shows comes from a [TrayModel], everything it hears goes out
// as a [TrayAction]. Specs: https://www.freedesktop.org/wiki/Specifications/StatusNotifierItem/ and
// libdbusmenu's com.canonical.dbusmenu.xml.

/** One IconPixmap entry, `(iiay)`: width, height, ARGB32 in network byte order. */
class SniPixmap(
    @field:Position(0) val width: Int,
    @field:Position(1) val height: Int,
    @field:Position(2) val data: ByteArray,
) : Struct()

/** The ToolTip property, `(sa(iiay)ss)`: icon name, icon pixmaps, title, description. */
class SniToolTip(
    @field:Position(0) val iconName: String,
    @field:Position(1) val pixmaps: List<SniPixmap>,
    @field:Position(2) val title: String,
    @field:Position(3) val description: String,
) : Struct()

@DBusInterfaceName("org.kde.StatusNotifierItem")
@Suppress("FunctionName")
interface StatusNotifierItem : DBusInterface {
    fun ContextMenu(x: Int, y: Int)
    fun Activate(x: Int, y: Int)
    fun SecondaryActivate(x: Int, y: Int)
    fun Scroll(delta: Int, orientation: String)

    class NewIcon(path: String) : DBusSignal(path)
    class NewAttentionIcon(path: String) : DBusSignal(path)
    class NewToolTip(path: String) : DBusSignal(path)
    class NewStatus(path: String, val status: String) : DBusSignal(path, status)
}

@DBusInterfaceName("org.kde.StatusNotifierWatcher")
@Suppress("FunctionName")
interface StatusNotifierWatcher : DBusInterface {
    fun RegisterStatusNotifierItem(service: String)
}

/** A menu node, `(ia{sv}av)`: id, properties, children (each a variant holding another node). */
class MenuLayout(
    @field:Position(0) val id: Int,
    @field:Position(1) val properties: Map<String, Variant<*>>,
    @field:Position(2) val children: List<Variant<*>>,
) : Struct()

/**
 * Two out-arguments. dbus-java reads a [Tuple]'s D-Bus types from the method's type arguments, so it has to be
 * generic: GetLayout answers `Out2<UInt32, MenuLayout>` (revision, node), AboutToShowGroup `Out2<List<Int>, List<Int>>`.
 */
class Out2<A, B>(@field:Position(0) val a: A, @field:Position(1) val b: B) : Tuple()

/** `(ia{sv})`: one item's properties. */
class MenuItemProperties(@field:Position(0) val id: Int, @field:Position(1) val properties: Map<String, Variant<*>>) : Struct()

/** `(isvu)`: one event of EventGroup. */
class MenuEvent(
    @field:Position(0) val id: Int,
    @field:Position(1) val eventId: String,
    @field:Position(2) val data: Variant<*>,
    @field:Position(3) val timestamp: UInt32,
) : Struct()

@DBusInterfaceName("com.canonical.dbusmenu")
@Suppress("FunctionName")
interface DbusMenu : DBusInterface {
    fun GetLayout(parentId: Int, recursionDepth: Int, propertyNames: List<String>): Out2<UInt32, MenuLayout>
    fun GetGroupProperties(ids: List<Int>, propertyNames: List<String>): List<MenuItemProperties>
    fun GetProperty(id: Int, name: String): Variant<*>
    fun Event(id: Int, eventId: String, data: Variant<*>, timestamp: UInt32)
    fun EventGroup(events: List<MenuEvent>): List<Int>
    fun AboutToShow(id: Int): Boolean
    fun AboutToShowGroup(ids: List<Int>): Out2<List<Int>, List<Int>>

    class LayoutUpdated(path: String, val revision: UInt32, val parent: Int) : DBusSignal(path, revision, parent)
}

private const val ITEM_PATH = "/StatusNotifierItem"
private const val MENU_PATH = "/MenuBar"
private const val WATCHER = "org.kde.StatusNotifierWatcher"
private const val PIXMAPS_SIG = "a(iiay)"

/** The menu as dbusmenu items: the status lines (greyed), a rule, then [TrayModel.items]; notes are greyed lines. */
internal data class MenuNode(val id: Int, val props: Map<String, Variant<*>>, val action: TrayAction?)

internal fun menuNodes(m: TrayModel): List<MenuNode> {
    fun label(text: String) = Variant(text.replace("_", "__"))
    fun info(id: Int, text: String) = MenuNode(id, mapOf("label" to label(text), "enabled" to Variant(false)), null)
    fun separator(id: Int) = MenuNode(id, mapOf("type" to Variant("separator")), null)
    val out = mutableListOf(info(1, m.statusLine))
    if (m.subLine.isNotEmpty()) out += info(2, m.subLine)
    out += separator(3)
    var id = 10
    for (item in m.items) when (item) {
        TrayItem.Separator -> out += separator(id++)
        is TrayItem.Action -> {
            out += MenuNode(id++, mapOf("label" to label(item.label), "enabled" to Variant(item.enabled)), item.action)
            item.note?.let { out += info(id++, it) }
        }
    }
    return out
}

/** The signals that tell the tray host to read the item again. */
internal enum class SniSignal { NewIcon, NewAttentionIcon, NewStatus, NewToolTip, LayoutUpdated }

/**
 * A new mark (state or palette): both pixmaps. The host caches AttentionIconPixmap separately and shows it while the
 * status is NeedsAttention, so it must be told about that one too, or it shows the old mark.
 */
internal val ICON_SIGNALS = listOf(SniSignal.NewIcon, SniSignal.NewAttentionIcon)

/** What changed from [old] to [new], as the signals to send, in order. */
internal fun signalsFor(old: TrayModel?, new: TrayModel): List<SniSignal> = buildList {
    if (old == null || menuNodes(old) != menuNodes(new)) add(SniSignal.LayoutUpdated)
    if (old?.icon != new.icon) {
        addAll(ICON_SIGNALS)
        add(SniSignal.NewStatus)
    }
    if (old?.statusLine != new.statusLine || old.subLine != new.subLine) add(SniSignal.NewToolTip)
}

internal fun sniStatus(icon: TrayIcon?) = if (icon == TrayIcon.Fault) "NeedsAttention" else "Active"

/** [TraySurfaces] on the session bus. [theme] picks the mark's colours for a dark or light panel. */
class SniTraySurfaces(
    private val theme: SystemTheme = PortalTheme(),
    private val log: (String) -> Unit = ::println,
) : TraySurfaces {
    private val serial = AtomicInteger()

    override fun open(onAction: (TrayAction) -> Unit, onActivate: () -> Unit): TraySurface? {
        val c = try {
            DBusConnectionBuilder.forSessionBus().build()
        } catch (e: Exception) {
            log("tray: no session bus (${e.javaClass.simpleName}: ${e.message})")
            return null
        }
        return try {
            SniTray(c, "org.kde.StatusNotifierItem-${ProcessHandle.current().pid()}-${serial.incrementAndGet()}",
                theme, onAction, onActivate, log).also { it.start() }
        } catch (e: Exception) {
            log("tray: couldn't put up the icon (${e.javaClass.simpleName}: ${e.message})")
            runCatching { c.close() }
            null
        }
    }
}

/**
 * One StatusNotifierItem on [conn] under [busName], with its dbusmenu. Registers with the StatusNotifierWatcher, and
 * again whenever a watcher appears (the panel restarted, or started after us at login). With no watcher it logs once
 * and stays absent until one appears.
 */
internal class SniTray(
    private val conn: DBusConnection,
    private val busName: String,
    private val theme: SystemTheme,
    private val onAction: (TrayAction) -> Unit,
    private val onActivate: () -> Unit,
    private val log: (String) -> Unit,
) : TraySurface {
    @Volatile private var model: TrayModel? = null
    /** The menu and its revision, swapped as one so GetLayout never pairs new nodes with an old revision. */
    private data class MenuSnapshot(val revision: Long, val nodes: List<MenuNode>)
    @Volatile private var snapshot = MenuSnapshot(1, emptyList())
    private val nodes: List<MenuNode> get() = snapshot.nodes
    @Volatile private var palette: IconPalette = IconPalette.Dark
    private var themeWatch: AutoCloseable? = null
    private var told = false

    private val item = object : StatusNotifierItem, Properties {
        override fun getObjectPath() = ITEM_PATH
        override fun ContextMenu(x: Int, y: Int) {}
        override fun Activate(x: Int, y: Int) = onActivate()
        override fun SecondaryActivate(x: Int, y: Int) = onActivate()
        override fun Scroll(delta: Int, orientation: String) {}

        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(iface: String, prop: String): A = itemProps()[prop] as A
        override fun <A : Any?> Set(iface: String, prop: String, value: A) {}
        override fun GetAll(iface: String): Map<String, Variant<*>> =
            if (iface == "org.kde.StatusNotifierItem") itemProps() else emptyMap()
    }

    private val menu = object : DbusMenu, Properties {
        override fun getObjectPath() = MENU_PATH

        override fun GetLayout(parentId: Int, recursionDepth: Int, propertyNames: List<String>): Out2<UInt32, MenuLayout> {
            val snap = snapshot
            val ns = snap.nodes
            val root = if (parentId == 0) {
                val kids = if (recursionDepth == 0) emptyList() else ns.map { Variant(leaf(it), "(ia{sv}av)") }
                MenuLayout(0, mapOf("children-display" to Variant("submenu")), kids)
            } else {
                ns.firstOrNull { it.id == parentId }?.let(::leaf) ?: MenuLayout(parentId, emptyMap(), emptyList())
            }
            return Out2(UInt32(snap.revision), root)
        }

        override fun GetGroupProperties(ids: List<Int>, propertyNames: List<String>): List<MenuItemProperties> {
            val ns = nodes
            val wanted = if (ids.isEmpty()) ns else ns.filter { it.id in ids }
            return wanted.map { MenuItemProperties(it.id, it.props) }
        }

        override fun GetProperty(id: Int, name: String): Variant<*> =
            nodes.firstOrNull { it.id == id }?.props?.get(name) ?: Variant("")

        override fun Event(id: Int, eventId: String, data: Variant<*>, timestamp: UInt32) {
            if (eventId != "clicked") return
            val n = nodes.firstOrNull { it.id == id } ?: return
            val enabled = (n.props["enabled"]?.value as? Boolean) != false
            if (enabled) n.action?.let(onAction)
        }

        override fun EventGroup(events: List<MenuEvent>): List<Int> {
            for (e in events) Event(e.id, e.eventId, e.data, e.timestamp)
            return emptyList()
        }

        override fun AboutToShow(id: Int) = false
        override fun AboutToShowGroup(ids: List<Int>): Out2<List<Int>, List<Int>> = Out2(emptyList(), emptyList())

        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(iface: String, prop: String): A = menuProps()[prop] as A
        override fun <A : Any?> Set(iface: String, prop: String, value: A) {}
        override fun GetAll(iface: String): Map<String, Variant<*>> =
            if (iface == "com.canonical.dbusmenu") menuProps() else emptyMap()
    }

    private fun leaf(n: MenuNode) = MenuLayout(n.id, n.props, emptyList())

    private fun pixmaps(icon: TrayIcon) = iconPixmaps(icon, palette).map { SniPixmap(it.size, it.size, it.argb) }

    private fun itemProps(): Map<String, Variant<*>> {
        val m = model
        val icon = pixmaps(m?.icon ?: TrayIcon.Off)
        val tip = listOfNotNull(m?.statusLine, m?.subLine?.takeIf { it.isNotEmpty() }).joinToString("\n")
        return mapOf(
            "Category" to Variant("ApplicationStatus"),
            "Id" to Variant("tandem"),
            "Title" to Variant("Tandem"),
            "Status" to Variant(sniStatus(m?.icon)),
            "WindowId" to Variant(0),
            "IconName" to Variant(""),
            "IconPixmap" to Variant(icon, PIXMAPS_SIG),
            "AttentionIconName" to Variant(""),
            "AttentionIconPixmap" to Variant(icon, PIXMAPS_SIG),
            "OverlayIconName" to Variant(""),
            "OverlayIconPixmap" to Variant(emptyList<SniPixmap>(), PIXMAPS_SIG),
            "AttentionMovieName" to Variant(""),
            "ToolTip" to Variant(SniToolTip("", emptyList(), "Tandem", tip), "(sa(iiay)ss)"),
            "ItemIsMenu" to Variant(false),
            "Menu" to Variant(DBusPath(MENU_PATH)),
        )
    }

    private fun menuProps(): Map<String, Variant<*>> = mapOf(
        "Version" to Variant(UInt32(3)),
        "TextDirection" to Variant("ltr"),
        "Status" to Variant("normal"),
        "IconThemePath" to Variant(emptyList<String>(), "as"),
    )

    fun start() {
        palette = if (runCatching { theme.isDark() }.getOrDefault(true)) IconPalette.Dark else IconPalette.Light
        conn.exportObject(ITEM_PATH, item)
        conn.exportObject(MENU_PATH, menu)
        conn.requestBusName(busName)
        conn.addSigHandler(DBus.NameOwnerChanged::class.java) { s ->
            if (s.name == WATCHER && s.newOwner.isNotEmpty()) register()
        }
        themeWatch = runCatching {
            theme.watch { dark ->
                palette = if (dark) IconPalette.Dark else IconPalette.Light
                ICON_SIGNALS.forEach(::send)
            }
        }.getOrNull()
        register()
    }

    @Synchronized
    private fun register() {
        try {
            val bus = conn.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java)
            if (!bus.NameHasOwner(WATCHER)) {
                if (!told) log("tray: no StatusNotifierWatcher on the session bus (no tray host); running without a tray icon")
                told = true
                return
            }
            conn.getRemoteObject(WATCHER, "/StatusNotifierWatcher", StatusNotifierWatcher::class.java)
                .RegisterStatusNotifierItem(busName)
            log("tray: icon up ($busName)")
            told = false
        } catch (e: Exception) {
            if (!told) log("tray: couldn't register with the tray host (${e.javaClass.simpleName}: ${e.message})")
            told = true
        }
    }

    @Synchronized
    override fun update(model: TrayModel) {
        val signals = signalsFor(this.model, model)
        this.model = model
        if (SniSignal.LayoutUpdated in signals) snapshot = MenuSnapshot(snapshot.revision + 1, menuNodes(model))
        signals.forEach(::send)
    }

    private fun send(s: SniSignal) {
        try {
            conn.sendMessage(when (s) {
                SniSignal.NewIcon -> StatusNotifierItem.NewIcon(ITEM_PATH)
                SniSignal.NewAttentionIcon -> StatusNotifierItem.NewAttentionIcon(ITEM_PATH)
                SniSignal.NewStatus -> StatusNotifierItem.NewStatus(ITEM_PATH, sniStatus(model?.icon))
                SniSignal.NewToolTip -> StatusNotifierItem.NewToolTip(ITEM_PATH)
                SniSignal.LayoutUpdated -> DbusMenu.LayoutUpdated(MENU_PATH, UInt32(snapshot.revision), 0)
            })
        } catch (e: Exception) {
            log("tray: signal not sent (${e.message})")
        }
    }

    override fun close() {
        runCatching { themeWatch?.close() }
        runCatching { conn.releaseBusName(busName) }
        runCatching { conn.close() }
    }
}
