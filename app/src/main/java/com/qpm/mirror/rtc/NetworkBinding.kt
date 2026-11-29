package com.qpm.mirror.rtc

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/**
 * 会话建立前的网络快照诊断 + 进程级网络绑定。
 *
 * 背景：真机上 WebRTC 只收集到虚拟网卡（26.26.26.1）一条 host candidate，
 * 而同一台设备的辅助 TCP 却能连到 192.168.1.x。说明局域网网卡客观存在，
 * 只是 native 的网络枚举没选到它。这里做两件事：
 *  1. 把所有 NetworkInterface / ConnectivityManager 网络写进应用日志，
 *     下次装机就能确认设备到底有哪些网络、WebRTC 为什么只看到一条；
 *  2. 找到与对端同 /16 网段的 [Network]，用 bindProcessToNetwork 把进程绑过去，
 *     让随后创建的 native socket 在正确的网卡上收集 candidate。
 *
 * 注意这是**进程级**绑定：会影响 UDP 发现、辅助 TCP 重连等其他网络请求。
 * 因此只在明确找到对端网段时才绑，且会话关闭必须解绑；owner 校验防止
 * 一条会话的解绑误伤另一条会话的绑定。
 */
object NetworkBinding {
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var bound: Network? = null

    @Volatile
    private var owner: Any? = null

    /** 会话创建 PeerConnection 之前调用。 */
    fun prepare(context: Context, peerHost: String?, token: Any) {
        // 上一条会话若绑过没解（异常路径），先收回来，避免叠加绑定。
        if (owner != null && owner !== token) releaseInternal()
        appContext = context.applicationContext
        val cm = appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            QpmRtcLog.w("Net", "ConnectivityManager 不可用，跳过网络诊断与绑定")
            return
        }
        logSnapshot(cm, "会话建立前", peerHost)
        val target = findReachableNetwork(cm, peerHost)
        if (target == null) {
            QpmRtcLog.w(
                "Net",
                "未找到与对端 $peerHost 同 /16 网段的 Network，保持系统默认网络" +
                    "（若此时 ICE 只收到虚拟网卡候选，说明 native 枚举没选中 Wi-Fi）"
            )
            return
        }
        runCatching {
            cm.bindProcessToNetwork(target.first)
            bound = target.first
            owner = token
            QpmRtcLog.i(
                "Net",
                "进程网络已绑定到 ${target.first}（IP=${target.second}），WebRTC 候选应在此网卡上收集"
            )
        }.onFailure {
            QpmRtcLog.w("Net", "bindProcessToNetwork 失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /** 会话关闭时调用；只有当初发起绑定的那个会话才有权解绑。 */
    fun release(token: Any) {
        if (owner !== token) return
        releaseInternal()
    }

    private fun releaseInternal() {
        val n = bound
        val cm = appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        // ConnectivityManager 没有 unbindProcessFromNetwork()：传 null 才是官方解绑方式。
        val result = runCatching { cm?.bindProcessToNetwork(null) }
        val err = result.exceptionOrNull()?.message
        QpmRtcLog.i("Net", "进程网络已解绑：$n" + if (err != null) "（失败：$err）" else "")
        bound = null
        owner = null
        appContext = null
    }

    /** 完整网络快照：网卡 IP + 每条 Android Network 的 LinkProperties。 */
    private fun logSnapshot(cm: ConnectivityManager, stage: String, peerHost: String?) {
        val ifaces = StringBuilder()
        runCatching {
            for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                val ips = Collections.list(ni.inetAddresses)
                    .joinToString(" ") { it.hostAddress ?: "?" }
                ifaces.append("[${ni.name}] ${ips}；")
            }
        }.onFailure {
            ifaces.append("枚举失败：${it.message}")
        }
        QpmRtcLog.i("Net", "$stage NetworkInterface：$ifaces")

        val nets = StringBuilder()
        runCatching {
            for (n in cm.allNetworks) {
                val lp = cm.getLinkProperties(n) ?: continue
                val caps = cm.getNetworkCapabilities(n)
                val ips = lp.linkAddresses
                    .mapNotNull { it.address as? Inet4Address }
                    .mapNotNull { it.hostAddress }
                nets.append(
                    "{$n if=${lp.interfaceName ?: "-"} ipv4=$ips " +
                        "wifi=${caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ?: false} " +
                        "vpn=${caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ?: false}} "
                )
            }
        }.onFailure {
            nets.append("枚举失败：${it.message}")
        }
        QpmRtcLog.i(
            "Net",
            "$stage allNetworks：$nets active=${cm.activeNetwork} peer=$peerHost"
        )
    }

    /** 找承载对端网段的 Network：返回它和该网络上的 IPv4 列表。 */
    private fun findReachableNetwork(
        cm: ConnectivityManager,
        peerHost: String?
    ): Pair<Network, String>? {
        val subnet = subnet16Of(peerHost) ?: return null
        for (n in cm.allNetworks) {
            val lp = cm.getLinkProperties(n) ?: continue
            val ips = lp.linkAddresses
                .mapNotNull { it.address as? Inet4Address }
                .mapNotNull { it.hostAddress }
            if (ips.any { it.startsWith(subnet) }) return n to ips.joinToString(",")
        }
        return null
    }

    private fun subnet16Of(host: String?): String? {
        if (host.isNullOrBlank()) return null
        val parts = host.split('.')
        if (parts.size != 4 || parts.any { it.toIntOrNull() == null }) return null
        return "${parts[0]}.${parts[1]}."
    }
}
