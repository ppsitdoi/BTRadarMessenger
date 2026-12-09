package com.btradar.messenger

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.*
import android.graphics.Color
import android.graphics.Typeface
import android.os.*
import android.text.InputType
import android.view.*
import android.widget.*
import java.io.*
import java.net.URL
import java.util.*
import java.util.concurrent.Executors

val APP_UUID: UUID = UUID.fromString("8f1c2e40-5b7a-4d3e-9a10-0c4b7a1e2d55")

class Dev(val addr: String, var name: String?, var rssi: Int, var cls: Int, var type: Int) {
    var connected = false; var vendor: String? = null; var lastTry = 0L
    fun label() = if (name.isNullOrBlank()) "Unnamed ($addr)" else name!!
    fun icon(): String = when (cls and 0x1F00) {
        BluetoothClass.Device.Major.PHONE -> "📱"; BluetoothClass.Device.Major.COMPUTER -> "💻"
        BluetoothClass.Device.Major.AUDIO_VIDEO -> "🎧"; BluetoothClass.Device.Major.WEARABLE -> "⌚"
        BluetoothClass.Device.Major.PERIPHERAL -> "⌨️"; BluetoothClass.Device.Major.HEALTH -> "❤️"
        BluetoothClass.Device.Major.IMAGING -> "🖨️"; BluetoothClass.Device.Major.TOY -> "🧸"
        else -> if (type == BluetoothDevice.DEVICE_TYPE_LE) "📡" else "📶"
    }
    fun kind(): String = when (cls and 0x1F00) {
        BluetoothClass.Device.Major.PHONE -> "Phone"; BluetoothClass.Device.Major.COMPUTER -> "Computer"
        BluetoothClass.Device.Major.AUDIO_VIDEO -> "Audio/Video"; BluetoothClass.Device.Major.WEARABLE -> "Wearable"
        BluetoothClass.Device.Major.PERIPHERAL -> "Peripheral"; BluetoothClass.Device.Major.HEALTH -> "Health"
        BluetoothClass.Device.Major.IMAGING -> "Imaging"; BluetoothClass.Device.Major.TOY -> "Toy"
        else -> if (type == BluetoothDevice.DEVICE_TYPE_LE) "BLE device" else "Unknown"
    }
}

@SuppressLint("MissingPermission")
class MainActivity : Activity() {
    private val bt: BluetoothAdapter? by lazy { (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter }
    private val devs = LinkedHashMap<String, Dev>()
    private val conns = HashMap<String, Conn>()
    private val io = Executors.newCachedThreadPool()
    private val ui = Handler(Looper.getMainLooper())
    private var autoConnect = true; private var openNet = false; private var server: BluetoothServerSocket? = null
    private var target: String? = null

    private lateinit var radar: RadarView; private lateinit var list: ListView
    private lateinit var chatList: ListView; private lateinit var status: TextView; private lateinit var targetLbl: TextView
    private lateinit var input: EditText; private lateinit var pageScan: View; private lateinit var pageChat: View
    private val chat = ArrayList<String>()
    private lateinit var devAdapter: ArrayAdapter<Dev>; private lateinit var chatAdapter: ArrayAdapter<String>

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun ui(f: () -> Unit) = ui.post(f)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        buildUi()
        val need = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.ACCESS_FINE_LOCATION)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        requestPermissions(need, 1)
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) { startAll() }

    private fun startAll() {
        val a = bt ?: return toast("Bluetooth not supported")
        if (!a.isEnabled) startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2)
        val f = IntentFilter().apply { addAction(BluetoothDevice.ACTION_FOUND); addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED); addAction(BluetoothDevice.ACTION_NAME_CHANGED) }
        registerReceiver(rx, f)
        a.bondedDevices.forEach { add(it, -60) }
        scanLoop(); startServer()
    }

    // ---------- scanning (every 30 s) ----------
    private val scanTick = object : Runnable { override fun run() { scanNow(); ui.postDelayed(this, 30_000) } }
    private fun scanLoop() { ui.removeCallbacks(scanTick); scanTick.run() }

    private fun scanNow() {
        val a = bt ?: return
        if (!a.isEnabled) return
        status.text = "🔍 Scanning…"
        if (a.isDiscovering) a.cancelDiscovery()
        a.startDiscovery()
        a.bluetoothLeScanner?.let { s ->
            s.startScan(leCb); ui.postDelayed({ try { s.stopScan(leCb) } catch (_: Exception) {} }, 10_000)
        }
    }
    private val leCb = object : ScanCallback() {
        override fun onScanResult(t: Int, r: ScanResult) { add(r.device, r.rssi) }
    }
    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                BluetoothDevice.ACTION_FOUND, BluetoothDevice.ACTION_NAME_CHANGED -> {
                    val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                    add(d, i.getShortExtra(BluetoothDevice.EXTRA_RSSI, -70).toInt())
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    status.text = "✔ ${devs.size} devices • ${conns.size} connected • next scan in 30s"
                    if (autoConnect) devs.values.toList().forEach { autoTry(it) }
                }
            }
        }
    }
    private fun add(d: BluetoothDevice, rssi: Int) {
        val x = devs.getOrPut(d.address) { Dev(d.address, d.name, rssi, d.bluetoothClass?.deviceClass ?: 0, d.type) }
        x.rssi = rssi; if (!d.name.isNullOrBlank()) x.name = d.name
        x.connected = conns.containsKey(d.address); refresh()
    }
    private fun refresh() {
        val l = devs.values.sortedByDescending { it.rssi }
        devAdapter.clear(); devAdapter.addAll(l); radar.devices = l
        targetLbl.text = "To: " + (target?.let { devs[it]?.label() } ?: "All connected (${conns.size})") + "  ✕"
    }

    // ---------- connections ----------
    private fun autoTry(d: Dev) {
        if (d.connected || System.currentTimeMillis() - d.lastTry < 120_000) return
        connect(d)
    }
    private fun connect(d: Dev) {
        d.lastTry = System.currentTimeMillis()
        io.execute {
            try {
                bt!!.cancelDiscovery()
                val s = bt!!.getRemoteDevice(d.addr).createInsecureRfcommSocketToServiceRecord(APP_UUID)
                s.connect(); Conn(s).start()
            } catch (e: Exception) { /* device doesn't run this app / unreachable */ }
        }
    }
    private fun startServer() { // "open network": accepts any number of clients at once
        io.execute {
            try {
                server = bt!!.listenUsingInsecureRfcommWithServiceRecord("BTRadarMessenger", APP_UUID)
                while (true) { val s = server!!.accept(); Conn(s).start() }
            } catch (_: Exception) {}
        }
    }
    inner class Conn(val sock: BluetoothSocket) {
        val dev: BluetoothDevice = sock.remoteDevice
        fun start() {
            conns[dev.address] = this
            ui { add(dev, devs[dev.address]?.rssi ?: -60); sys("Connected: ${dev.name ?: dev.address}") }
            io.execute {
                try { BufferedReader(InputStreamReader(sock.inputStream)).forEachLine { onLine(this, it) } } catch (_: Exception) {}
                close()
            }
        }
        fun send(t: String) = io.execute { try { sock.outputStream.write((t + "\n").toByteArray()); sock.outputStream.flush() } catch (_: Exception) { close() } }
        fun close() { try { sock.close() } catch (_: Exception) {}; conns.remove(dev.address); ui { devs[dev.address]?.connected = false; refresh(); sys("Disconnected: ${dev.name ?: dev.address}") } }
    }
    private fun onLine(from: Conn, line: String) {
        ui { chat.add("◀ ${from.dev.name ?: from.dev.address}: $line"); chatAdapter.notifyDataSetChanged(); chatList.setSelection(chat.size) }
        if (openNet) conns.values.filter { it !== from }.forEach { it.send("[${from.dev.name ?: from.dev.address}] $line") }
    }
    private fun sys(m: String) { chat.add("• $m"); chatAdapter.notifyDataSetChanged() }
    private fun sendMsg() {
        val t = input.text.toString().trim(); if (t.isEmpty()) return
        val targets = target?.let { listOfNotNull(conns[it]) } ?: conns.values.toList()
        if (targets.isEmpty()) return toast("No connected device")
        targets.forEach { it.send(t) }
        chat.add("▶ You: $t"); chatAdapter.notifyDataSetChanged(); chatList.setSelection(chat.size); input.setText("")
    }

    // ---------- device info (offline + internet) ----------
    private fun showInfo(d: Dev) {
        val base = "Name: ${d.label()}\nAddress: ${d.addr}\nType: ${d.kind()}\nSignal: ${d.rssi} dBm\n" +
            "Class: 0x${Integer.toHexString(d.cls)}\nTransport: " + (when (d.type) { 1 -> "Classic"; 2 -> "BLE"; 3 -> "Dual"; else -> "?" }) +
            "\nBond: " + (if (bt!!.getRemoteDevice(d.addr).bondState == BluetoothDevice.BOND_BONDED) "Paired" else "Not paired")
        val tv = TextView(this).apply { setPadding(dp(20), dp(16), dp(20), dp(8)); text = base + "\nManufacturer: looking up…" }
        AlertDialog.Builder(this).setTitle("${d.icon()} ${d.label()}").setView(tv).setPositiveButton("Close", null).show()
        io.execute { // OUI vendor lookup via the internet
            val v = d.vendor ?: try { URL("https://api.macvendors.com/" + d.addr).readText() } catch (e: Exception) { "unknown (offline or private address)" }
            d.vendor = v; ui { tv.text = base + "\nManufacturer: $v" }
        }
    }

    // ---------- UI ----------
    private fun btn(t: String, c: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setTextColor(Color.WHITE); setBackgroundColor(0xFF12304F.toInt()); setOnClickListener { c() } }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF0A1A2F.toInt()); setPadding(0, dp(28), 0, 0) }
        root.addView(TextView(this).apply { text = "📡 BT Radar Messenger"; textSize = 22f; setTextColor(0xFF00E5FF.toInt()); typeface = Typeface.DEFAULT_BOLD; setPadding(dp(16), dp(8), dp(16), dp(4)) })
        status = TextView(this).apply { setTextColor(Color.LTGRAY); setPadding(dp(16), 0, dp(16), dp(8)); text = "Starting…" }
        root.addView(status)
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabs.addView(btn("Radar") { pageScan.visibility = View.VISIBLE; pageChat.visibility = View.GONE }, LinearLayout.LayoutParams(0, -2, 1f))
        tabs.addView(btn("Messenger") { pageScan.visibility = View.GONE; pageChat.visibility = View.VISIBLE }, LinearLayout.LayoutParams(0, -2, 1f))
        tabs.addView(btn("Scan now") { scanNow() }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(tabs)

        // Page 1: radar + options + list
        radar = RadarView(this)
        val sw1 = Switch(this).apply { text = "Auto-connect"; isChecked = true; setTextColor(Color.WHITE); setOnCheckedChangeListener { _, c -> autoConnect = c } }
        val sw2 = Switch(this).apply { text = "Open network (relay)"; setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, c -> openNet = c
                if (c) startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)) } }
        val opts = LinearLayout(this).apply { setPadding(dp(12), dp(6), dp(12), dp(6)) }
        opts.addView(sw1, LinearLayout.LayoutParams(0, -2, 1f)); opts.addView(sw2, LinearLayout.LayoutParams(0, -2, 1f))
        devAdapter = object : ArrayAdapter<Dev>(this, 0) {
            override fun getView(p: Int, v: View?, g: ViewGroup): View {
                val d = getItem(p)!!
                val row = LinearLayout(context).apply { setPadding(dp(14), dp(10), dp(14), dp(10)); gravity = Gravity.CENTER_VERTICAL
                    setBackgroundColor(if (d.connected) 0xFF0F3D2E.toInt() else 0xFF0E2238.toInt()) }
                row.addView(TextView(context).apply { text = d.icon(); textSize = 28f; setPadding(0, 0, dp(14), 0) })
                val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(context).apply { text = d.label(); textSize = 16f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD })
                col.addView(TextView(context).apply { text = "${d.kind()} • ${d.rssi} dBm • " + (if (d.connected) "Connected" else "Tap to connect"); setTextColor(Color.LTGRAY); textSize = 12f })
                row.addView(col)
                return row
            }
        }
        list = ListView(this).apply { adapter = devAdapter; dividerHeight = dp(2)
            setOnItemClickListener { _, _, i, _ -> val d = devAdapter.getItem(i)!!; target = d.addr; if (!d.connected) { connect(d); toast("Connecting…") } else toast("Chat target set"); refresh() }
            setOnItemLongClickListener { _, _, i, _ -> showInfo(devAdapter.getItem(i)!!); true } }
        pageScan = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL
            addView(radar, LinearLayout.LayoutParams(-1, dp(280))); addView(opts); addView(list, LinearLayout.LayoutParams(-1, 0, 1f)) }

        // Page 2: messenger
        chatAdapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, chat) {
            override fun getView(p: Int, v: View?, g: ViewGroup): View = super.getView(p, v, g).also {
                val t = it as TextView; val s = getItem(p)!!; t.setTextColor(Color.WHITE)
                t.setBackgroundColor(if (s.startsWith("▶")) 0xFF1B4F8A.toInt() else if (s.startsWith("◀")) 0xFF22384F.toInt() else 0x00000000)
            }
        }
        chatList = ListView(this).apply { adapter = chatAdapter; dividerHeight = dp(3); divider = null; transcriptMode = ListView.TRANSCRIPT_MODE_NORMAL }
        targetLbl = TextView(this).apply { setTextColor(0xFF00E5FF.toInt()); setPadding(dp(16), dp(8), dp(16), dp(8)); setOnClickListener { target = null; refresh() } }
        input = EditText(this).apply { hint = "Type a message"; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE); inputType = InputType.TYPE_CLASS_TEXT; imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, _, _ -> sendMsg(); true } }
        val bar = LinearLayout(this).apply { addView(input, LinearLayout.LayoutParams(0, -2, 1f)); addView(btn("Send") { sendMsg() }) }
        pageChat = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE
            addView(targetLbl); addView(chatList, LinearLayout.LayoutParams(-1, 0, 1f)); addView(bar) }

        root.addView(pageScan, LinearLayout.LayoutParams(-1, 0, 1f)); root.addView(pageChat, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null); try { unregisterReceiver(rx) } catch (_: Exception) {}
        try { server?.close() } catch (_: Exception) {}; conns.values.toList().forEach { it.close() }; super.onDestroy()
    }
}
