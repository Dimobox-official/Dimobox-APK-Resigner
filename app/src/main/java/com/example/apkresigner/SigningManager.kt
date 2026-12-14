package com.example.apkresigner

import android.content.Context
import com.android.apksig.ApkSigner
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date

/**
 * Управляет собственным keystore приложения и переподписывает APK.
 *
 * Ключ генерируется один раз (self-signed RSA-2048, срок ~30 лет) и хранится
 * в приватном хранилище приложения в формате PKCS12. Все переподписанные APK
 * получают одну и ту же подпись — значит, их можно обновлять друг поверх друга.
 */
class SigningManager(private val context: Context) {

    private val keystoreFile: File get() = File(context.filesDir, "resigner.p12")
    private val alias = "resigner"
    private val password = "resigner".toCharArray()

    /** Возвращает (приватный ключ, цепочка сертификатов), создавая keystore при первом запуске. */
    private fun loadOrCreateKey(log: (String) -> Unit): Pair<PrivateKey, List<X509Certificate>> {
        val ks = KeyStore.getInstance("PKCS12")
        if (keystoreFile.exists()) {
            keystoreFile.inputStream().use { ks.load(it, password) }
            log("Keystore найден: ${keystoreFile.name}")
        } else {
            log("Keystore не найден — генерирую новый ключ (RSA-2048)…")
            ks.load(null, null)
            val (key, cert) = generateSelfSigned()
            ks.setKeyEntry(alias, key, password, arrayOf(cert))
            keystoreFile.outputStream().use { ks.store(it, password) }
            log("Keystore создан.")
        }
        val key = ks.getKey(alias, password) as PrivateKey
        val cert = ks.getCertificate(alias) as X509Certificate
        return key to listOf(cert)
    }

    private fun generateSelfSigned(): Pair<PrivateKey, X509Certificate> {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 60 * 60 * 1000)              // вчера (запас на часы)
        val notAfter = Date(now + 30L * 365 * 24 * 60 * 60 * 1000)    // ~30 лет
        val dn = X500Name("CN=APK Resigner, O=Local, C=US")
        val serial = BigInteger(64, SecureRandom())

        val builder = JcaX509v3CertificateBuilder(dn, serial, notBefore, notAfter, dn, kp.public)
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(kp.private)
        val holder = builder.build(signer)
        val cert = JcaX509CertificateConverter().getCertificate(holder)
        return kp.private to cert
    }

    /**
     * Переподписывает [input] -> [output] подписями v2 + v3.
     *
     * v1 (JAR) не ставим: она нужна только Android 6 и ниже, а это приложение работает
     * с Android 8 (minSdk 26). Без v1 apksig не распаковывает и не хеширует каждый файл —
     * подпись больших APK становится в разы быстрее.
     * @return файл [output].
     */
    fun resign(input: File, output: File, log: (String) -> Unit): File {
        val (privateKey, certs) = loadOrCreateKey(log)

        val signerConfig = ApkSigner.SignerConfig.Builder("resigner", privateKey, certs).build()

        if (output.exists()) output.delete()

        log("Подписываю (v2 + v3)…")
        val apkSigner = ApkSigner.Builder(listOf(signerConfig))
            .setInputApk(input)
            .setOutputApk(output)
            .setMinSdkVersion(24)
            .setV1SigningEnabled(false)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .setV4SigningEnabled(false)
            // apksig сам выравнивает (zipalign) несжатые записи при подписи
            .setAlignmentPreserved(false)
            .build()
        apkSigner.sign()
        log("Готово: ${output.name} (${output.length() / 1024} КБ)")
        return output
    }
}
