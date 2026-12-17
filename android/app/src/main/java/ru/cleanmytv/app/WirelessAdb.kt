package ru.cleanmytv.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Отладка по Wi-Fi (Wireless debugging): поиск TV по mDNS, сопряжение по шестизначному
 * коду и подключение по TLS. Нужна там, где порт 5555 не открывается — обычно на Google TV.
 *
 * Сопряжение регистрирует на TV наш ключ, поэтому код нужен только один раз: дальше
 * приложение находит сервис подключения и входит без него.
 */
class WirelessAdb(private val context: Context) : AbsAdbConnectionManager() {

    private val ownKey: PrivateKey
    private val ownCertificate: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        setTimeout(20, TimeUnit.SECONDS)
        setThrowOnUnauthorised(false)
        val identity = Identity.load(context)
        ownKey = identity.first
        ownCertificate = identity.second
    }

    override fun getPrivateKey(): PrivateKey = ownKey

    override fun getCertificate(): Certificate = ownCertificate

    override fun getDeviceName(): String = "CleanMyTV"

    fun connectTo(host: String, port: Int): Boolean = connect(host, port)

    fun pairWith(host: String, port: Int, code: String) {
        pair(host, port, code)
    }

    /** disconnect, а не close: close() уничтожает ключ, а он ещё пригодится следующему подключению. */
    override fun close() {
        try {
            disconnect()
        } catch (_: Throwable) {
        }
    }

    /** Найденный в сети сервис ADB: адрес и порт. */
    data class Discovered(val host: String, val port: Int)

    companion object {
        const val CONNECT_SERVICE = "adb-tls-connect"
        const val PAIRING_SERVICE = "adb-tls-pairing"

        /** Ищет объявленный в сети сервис ADB: подключение или сопряжение. */
        fun discover(context: Context, service: String, timeoutMs: Long): Discovered? {
            val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return null
            val found = AtomicReference<Discovered?>(null)
            val latch = CountDownLatch(1)
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    latch.countDown()
                }

                override fun onDiscoveryStopped(serviceType: String) = Unit

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    latch.countDown()
                }

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    try {
                        nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit

                            override fun onServiceResolved(info: NsdServiceInfo) {
                                val address = info.host ?: if (Build.VERSION.SDK_INT >= 34) {
                                    info.hostAddresses.firstOrNull()
                                } else {
                                    null
                                }
                                val host = address?.hostAddress
                                if (host.isNullOrBlank() || info.port <= 0) return
                                found.compareAndSet(null, Discovered(host, info.port))
                                latch.countDown()
                            }
                        })
                    } catch (_: Throwable) {
                    }
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            }
            try {
                nsd.discoverServices("_$service._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
            } finally {
                try {
                    nsd.stopServiceDiscovery(listener)
                } catch (_: Throwable) {
                }
            }
            return found.get()
        }

        /** Сопряжение одноразовое: код регистрирует ключ, само подключение идёт отдельно. */
        fun pairOnce(context: Context, host: String, port: Int, code: String) {
            val manager = WirelessAdb(context)
            try {
                manager.pairWith(host, port, code)
            } finally {
                manager.close()
            }
        }
    }

    /**
     * Ключ и самоподписанный сертификат для TLS. TV запоминает открытый ключ при
     * сопряжении, поэтому файлы должны переживать перезапуски приложения.
     */
    private object Identity {

        fun load(context: Context): Pair<PrivateKey, Certificate> {
            val dir = File(context.filesDir, "wireless").apply { mkdirs() }
            val keyFile = File(dir, "key.der")
            val certFile = File(dir, "cert.der")
            if (keyFile.exists() && certFile.exists()) {
                try {
                    val key = KeyFactory.getInstance("RSA")
                        .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                    val cert = certFile.inputStream().use {
                        CertificateFactory.getInstance("X.509").generateCertificate(it)
                    }
                    return key to cert
                } catch (_: Throwable) {
                    // Повреждённые файлы просто перегенерируем: понадобится новое сопряжение.
                }
            }
            val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
            val pair = generator.generateKeyPair()
            val cert = selfSigned(pair.private, pair.public)
            keyFile.writeBytes(pair.private.encoded)
            certFile.writeBytes(cert.encoded)
            return pair.private to cert
        }

        private fun selfSigned(privateKey: PrivateKey, publicKey: PublicKey): Certificate {
            val now = System.currentTimeMillis()
            val name = X500Name("CN=CleanMyTV")
            val builder = JcaX509v3CertificateBuilder(
                name,
                BigInteger.valueOf(now),
                Date(now - DAY_MS),
                Date(now + 10L * 365 * DAY_MS),
                name,
                publicKey
            )
            builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
            builder.addExtension(
                Extension.keyUsage,
                true,
                KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment)
            )
            val signer = JcaContentSignerBuilder("SHA256withRSA").build(privateKey)
            return JcaX509CertificateConverter().getCertificate(builder.build(signer))
        }

        private const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
