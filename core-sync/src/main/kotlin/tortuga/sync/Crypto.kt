package tortuga.sync

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.security.*
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Date
import javax.net.ssl.*

object Crypto {
    private val rnd = SecureRandom()
    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun sha256(b: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(b))
    fun sha256(f: File) = f.inputStream().use { sha256(it) }
    fun sha256(i: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(1 shl 16)
        while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        return hex(md.digest())
    }
    fun token(n: Int = 24): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(n).also { rnd.nextBytes(it) })
    fun code(n: Int = 6) = (1..n).map { "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"[rnd.nextInt(32)] }.joinToString("")
    fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
    fun unb64(s: String): ByteArray = Base64.getDecoder().decode(s)

    /** TLS context that trusts exactly one server certificate (SHA-256 of its DER). */
    fun pinned(fp: String): SSLContext = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {}
            override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {
                if (c.isEmpty() || sha256(c[0].encoded) != fp) throw CertificateException("Tortuga certificate mismatch")
            }
            override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
        }), rnd)
    }

    fun verify(pubB64: String, body: String, sig: String): Boolean = runCatching {
        val pub = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(unb64(pubB64)))
        Signature.getInstance("SHA256withRSA").run { initVerify(pub); update(body.toByteArray()); verify(unb64(sig)) }
    }.getOrDefault(false)
}

/** The server's long-lived key + self-signed certificate; its fingerprint is pinned by every paired phone. */
class Identity(dir: File) {
    private val pass = "tortuga".toCharArray()
    private val file = File(dir, "identity.p12")
    val ks: KeyStore = KeyStore.getInstance("PKCS12")
    val key: PrivateKey
    val cert: X509Certificate

    init {
        dir.mkdirs()
        if (file.exists()) file.inputStream().use { ks.load(it, pass) } else {
            ks.load(null, pass)
            val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val name = X500Name("CN=Tortuga Vault"); val now = System.currentTimeMillis()
            val holder = JcaX509v3CertificateBuilder(name, BigInteger.valueOf(now), Date(now - 86_400_000L), Date(now + 30L * 365 * 86_400_000L), name, kp.public)
                .build(JcaContentSignerBuilder("SHA256withRSA").build(kp.private))
            ks.setKeyEntry("t", kp.private, pass, arrayOf(JcaX509CertificateConverter().getCertificate(holder)))
            file.outputStream().use { ks.store(it, pass) }
        }
        key = ks.getKey("t", pass) as PrivateKey
        cert = ks.getCertificate("t") as X509Certificate
    }

    val fp: String = Crypto.sha256(cert.encoded)
    val id get() = fp.take(12)
    val pub: String get() = Crypto.b64(cert.publicKey.encoded)

    fun serverSockets(): SSLServerSocketFactory {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, pass) }
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }.serverSocketFactory
    }

    fun sign(body: String): String = Crypto.b64(Signature.getInstance("SHA256withRSA").run { initSign(key); update(body.toByteArray()); sign() })
}
