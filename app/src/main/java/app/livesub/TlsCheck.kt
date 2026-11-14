package app.livesub

import android.annotation.SuppressLint
import java.net.InetSocketAddress
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * 加密连接的证书问题：服务器出示的证书手机不认。
 *
 * 绝大多数是网络或手机上的软件把加密连接截了下来、换上自己的证书：
 * 公共 Wi-Fi 还没登录时的登录页、VPN / 加速器、广告拦截或代理软件的 HTTPS 过滤、公司或学校网络的安全网关。
 * 这种情况重试没用，要直接告诉用户。
 */
object TlsCheck {
    const val FRIENDLY =
        "无法建立安全连接：收到的证书手机不认，通常是当前网络或手机上的软件拦截了加密连接" +
            "（例如公共 Wi-Fi 还没登录、VPN / 加速器、广告拦截或代理软件的 HTTPS 过滤）。" +
            "请先用浏览器打开任意网页确认网络已登录，或关闭这类软件、换成移动数据后再试。"

    /** 断开原因像不像证书不被信任。 */
    fun isCertError(reason: String): Boolean {
        val r = reason.lowercase()
        return r.contains("trust anchor") || r.contains("certpathvalidator") ||
            r.contains("certificateexception") || r.contains("sslpeerunverified") ||
            r.contains("not verified:")
    }

    fun isCertError(t: Throwable?): Boolean {
        var e = t
        var depth = 0
        while (e != null && depth++ < 8) {
            if (e is CertificateException || isCertError(e.javaClass.name + ": " + e.message)) return true
            e = e.cause
        }
        return false
    }

    /**
     * 单独连一次，看对方出示的证书是谁签发的，用来判断是谁在拦截。
     * 这个诊断连接总是拒绝证书，握手不会完成，不会通过它发出任何数据。会阻塞几秒，别在主线程调用。
     */
    // 这里的证书检查总是拒绝，只用来读出对方的证书，不会放行任何连接
    @SuppressLint("CustomX509TrustManager")
    fun describePeer(host: String, port: Int = 443): String = try {
        var chain: Array<X509Certificate>? = null
        val recorder = object : X509TrustManager {
            override fun checkClientTrusted(certs: Array<X509Certificate>, authType: String) {
                throw CertificateException("仅用于诊断")
            }

            override fun checkServerTrusted(certs: Array<X509Certificate>, authType: String) {
                chain = certs
                throw CertificateException("仅用于诊断")
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf(recorder), null)
        (context.socketFactory.createSocket() as SSLSocket).use { socket ->
            socket.connect(InetSocketAddress(host, port), 5000)
            socket.soTimeout = 5000
            val params = socket.sslParameters
            params.serverNames = listOf(SNIHostName(host))
            socket.sslParameters = params
            try {
                socket.startHandshake()
            } catch (e: Exception) {
                // 预期之中：诊断用的证书检查总是拒绝
            }
        }
        chain?.take(2)?.joinToString(" ← ") {
            "${it.subjectX500Principal.name.take(120)}（签发者：${it.issuerX500Principal.name.take(120)}）"
        } ?: "没有拿到证书"
    } catch (e: Exception) {
        "诊断连接也失败：${e.javaClass.simpleName}: ${e.message}"
    }
}
