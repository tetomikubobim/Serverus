package com.serverus.server

import org.w3c.dom.Element
import java.io.File
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory

/** 읽기 전용 미디어 서버(UPnP AV). 규격에 로그인이 없으므로 기본은 꺼짐이고, 켜면 같은 네트워크에서 누구나 미디어를 볼 수 있다. */
class Dlna(private val httpPort: Int, id: String, private val tree: () -> ShareTree) {
    private val uuid = UUID.nameUUIDFromBytes(id.toByteArray()).toString()
    @Volatile private var sock: MulticastSocket? = null
    private val group = InetSocketAddress(InetAddress.getByName("239.255.255.250"), 1900)
    val running get() = sock?.isClosed == false

    private val types = listOf("upnp:rootdevice", "uuid:$uuid", DEVICE, CONTENT, CONNECTION)
    private fun usn(t: String) = if (t.startsWith("uuid:")) t else "uuid:$uuid::$t"

    private fun lan(): List<NetworkInterface> = NetworkInterface.getNetworkInterfaces().toList()
        .filter { runCatching { it.isUp && !it.isLoopback && !it.isPointToPoint && it.supportsMulticast() }.getOrDefault(false) && it.inetAddresses.toList().any { a -> a is java.net.Inet4Address } }

    fun start() {
        val s = MulticastSocket(null as java.net.SocketAddress?)
        s.reuseAddress = true
        s.bind(InetSocketAddress(1900))
        sock = s
        rejoin()
        Thread({
            val b = ByteArray(2048)
            while (!s.isClosed) try {
                val p = DatagramPacket(b, b.size); s.receive(p)
                val t = String(p.data, 0, p.length)
                if (!t.startsWith("M-SEARCH") || !ShareTree.allowed(p.address)) continue
                val st = Regex("(?im)^ST:\\s*(.+?)\\s*$").find(t)?.groupValues?.get(1) ?: continue
                val me = java.net.DatagramSocket().use { it.connect(p.address, 9); it.localAddress.hostAddress }
                types.filter { st == "ssdp:all" || st == it }.forEach {
                    val r = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nEXT:\r\nLOCATION: http://$me:$httpPort/dlna/device.xml\r\nSERVER: Android UPnP/1.0 Serverus/1.0\r\nST: $it\r\nUSN: ${usn(it)}\r\n\r\n".toByteArray()
                    s.send(DatagramPacket(r, r.size, p.socketAddress))
                }
            } catch (_: Exception) { if (!s.isClosed) Thread.sleep(100) }
        }, "ssdp").apply { isDaemon = true }.start()
    }

    /** 네트워크가 바뀌면 다시 불러야 새 인터페이스에서도 찾아진다 */
    fun rejoin() { val s = sock ?: return; lan().forEach { runCatching { s.joinGroup(group, it) } }; notify("ssdp:alive") }

    private fun notify(nts: String) {
        val s = sock ?: return
        for (n in lan()) {
            val me = n.inetAddresses.toList().first { it is java.net.Inet4Address }.hostAddress
            for (t in types) runCatching {
                s.networkInterface = n
                val b = "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nCACHE-CONTROL: max-age=1800\r\nLOCATION: http://$me:$httpPort/dlna/device.xml\r\nNT: $t\r\nNTS: $nts\r\nSERVER: Android UPnP/1.0 Serverus/1.0\r\nUSN: ${usn(t)}\r\n\r\n".toByteArray()
                s.send(DatagramPacket(b, b.size, group))
            }
        }
    }

    fun stop() { runCatching { notify("ssdp:byebye") }; runCatching { sock?.close() }; sock = null }

    /** HttpServer 가 받은 /dlna/ 요청을 처리한다 */
    fun handle(r: HttpServer.Request): Boolean {
        if (!r.path.startsWith("/dlna/") || !running) return false
        val p = r.path.removePrefix("/dlna/")
        when {
            p == "device.xml" -> r.send(200, device(), XML)
            p == "content.xml" -> r.send(200, scpd("Browse" to listOf("ObjectID" to "in", "BrowseFlag" to "in", "Filter" to "in", "StartingIndex" to "in", "RequestedCount" to "in", "SortCriteria" to "in", "Result" to "out", "NumberReturned" to "out", "TotalMatches" to "out", "UpdateID" to "out")), XML)
            p == "connection.xml" -> r.send(200, scpd("GetProtocolInfo" to listOf("Source" to "out", "Sink" to "out")), XML)
            p == "control" -> control(r)
            p.startsWith("f/") -> {
                val n = tree().resolve(p.removePrefix("f/"))
                val f = n?.file
                if (f == null || !f.isFile || !media(f.name)) r.send(404) else r.file(f, "transferMode.dlna.org" to "Streaming", "contentFeatures.dlna.org" to FEATURES)
            }
            r.method == "SUBSCRIBE" -> r.send(200, h = arrayOf("SID" to "uuid:${UUID.randomUUID()}", "TIMEOUT" to "Second-1800"))
            else -> r.send(404)
        }
        return true
    }

    private fun control(r: HttpServer.Request) {
        val f = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true; isExpandEntityReferences = false }
        val data = ByteArray(minOf(r.length ?: 0, 65_536).toInt()); java.io.DataInputStream(r.body).readFully(data)
        val action = r.headers["soapaction"].orEmpty().trim('"').substringAfter('#')
        val body = f.newDocumentBuilder().parse(data.inputStream()).documentElement
        fun arg(n: String) = (body.getElementsByTagName(n).item(0) as? Element)?.textContent.orEmpty()
        val out = when (action) {
            "Browse" -> {
                val id = arg("ObjectID").ifEmpty { "0" }
                val path = if (id == "0") "/" else id
                val n = tree().resolve(path)
                if (n == null || !n.exists) return r.send(500, soap("<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>701</errorCode></UPnPError></detail></s:Fault>"), XML)
                val all = if (arg("BrowseFlag") == "BrowseMetadata") listOf(item(path, n.file, n.isDir, r.host))
                else tree().children(n).filter { (name, x) -> !name.startsWith(".") && (x.isDirectory || media(name)) }
                    .sortedWith(compareBy({ !it.second.isDirectory }, { it.first.lowercase() })).map { (name, x) -> item(path.trimEnd('/') + "/" + name, x, x.isDirectory, r.host) }
                val from = arg("StartingIndex").toIntOrNull() ?: 0
                val part = all.drop(from).let { l -> (arg("RequestedCount").toIntOrNull() ?: 0).let { if (it > 0) l.take(it) else l } }
                val didl = part.joinToString("", """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">""", "</DIDL-Lite>")
                """<u:BrowseResponse xmlns:u="$CONTENT"><Result>${HttpServer.xml(didl)}</Result><NumberReturned>${part.size}</NumberReturned><TotalMatches>${all.size}</TotalMatches><UpdateID>1</UpdateID></u:BrowseResponse>"""
            }
            "GetProtocolInfo" -> """<u:GetProtocolInfoResponse xmlns:u="$CONNECTION"><Source>http-get:*:*:*</Source><Sink></Sink></u:GetProtocolInfoResponse>"""
            else -> return r.send(500)
        }
        r.send(200, soap(out), XML)
    }

    private fun item(path: String, f: File?, dir: Boolean, host: String): String {
        val id = HttpServer.xml(if (path == "/") "0" else path)
        val parent = HttpServer.xml(if (path == "/") "-1" else path.substringBeforeLast('/').ifEmpty { "0" })
        val title = HttpServer.xml(if (path == "/") "Serverus" else path.substringAfterLast('/'))
        if (dir) return """<container id="$id" parentID="$parent" restricted="1"><dc:title>$title</dc:title><upnp:class>object.container.storageFolder</upnp:class></container>"""
        val mime = HttpServer.mime(f!!.name).substringBefore(';')
        val url = "http://$host/dlna/f" + path.split('/').joinToString("/") { HttpServer.enc(it) }
        val cls = when (mime.substringBefore('/')) { "video" -> "videoItem"; "audio" -> "audioItem.musicTrack"; else -> "imageItem.photo" }
        return """<item id="$id" parentID="$parent" restricted="1"><dc:title>$title</dc:title><upnp:class>object.item.$cls</upnp:class><res size="${f.length()}" protocolInfo="http-get:*:$mime:$FEATURES">${HttpServer.xml(url)}</res></item>"""
    }

    private fun soap(b: String) = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>$b</s:Body></s:Envelope>""".toByteArray()

    private fun device(): ByteArray {
        fun svc(t: String, id: String, x: String) = "<service><serviceType>$t</serviceType><serviceId>urn:upnp-org:serviceId:$id</serviceId><SCPDURL>/dlna/$x.xml</SCPDURL><controlURL>/dlna/control</controlURL><eventSubURL>/dlna/event</eventSubURL></service>"
        return """<?xml version="1.0" encoding="utf-8"?><root xmlns="urn:schemas-upnp-org:device-1-0"><specVersion><major>1</major><minor>0</minor></specVersion><device><deviceType>$DEVICE</deviceType><friendlyName>Serverus</friendlyName><manufacturer>Serverus</manufacturer><modelName>Serverus</modelName><UDN>uuid:$uuid</UDN><dlna:X_DLNADOC xmlns:dlna="urn:schemas-dlna-org:device-1-0">DMS-1.50</dlna:X_DLNADOC><serviceList>${svc(CONTENT, "ContentDirectory", "content")}${svc(CONNECTION, "ConnectionManager", "connection")}</serviceList></device></root>""".toByteArray()
    }

    private fun scpd(a: Pair<String, List<Pair<String, String>>>): ByteArray =
        ("""<?xml version="1.0" encoding="utf-8"?><scpd xmlns="urn:schemas-upnp-org:service-1-0"><specVersion><major>1</major><minor>0</minor></specVersion><actionList><action><name>${a.first}</name><argumentList>""" +
            a.second.joinToString("") { (n, d) -> "<argument><name>$n</name><direction>$d</direction><relatedStateVariable>A_ARG_TYPE_$n</relatedStateVariable></argument>" } + "</argumentList></action></actionList><serviceStateTable>" +
            a.second.joinToString("") { (n, _) -> """<stateVariable sendEvents="no"><name>A_ARG_TYPE_$n</name><dataType>string</dataType></stateVariable>""" } + "</serviceStateTable></scpd>").toByteArray()

    companion object {
        private const val DEVICE = "urn:schemas-upnp-org:device:MediaServer:1"
        private const val CONTENT = "urn:schemas-upnp-org:service:ContentDirectory:1"
        private const val CONNECTION = "urn:schemas-upnp-org:service:ConnectionManager:1"
        private const val FEATURES = "DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        private const val XML = "text/xml; charset=\"utf-8\""
        fun media(name: String) = HttpServer.mime(name).let { it.startsWith("video/") || it.startsWith("audio/") || (it.startsWith("image/") && !it.contains("svg")) }
    }
}
