package dev.surfloader.manager.patcher;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Date;

/**
 * Persistent APK signing identity stored in the manager's private data
 * directory as a PKCS#12 keystore. The same key is reused for every patch so
 * Android accepts the new APK as an in-place update of the previous patch.
 */
public final class SigningIdentity {
    private static final String KEY_ALIAS = "surfloader";
    private static final String KEYSTORE_NAME = "signing.p12";
    private static final String PASSWORD_NAME = "signing.pass";
    private static final int KEY_SIZE = 2048;
    private static final long VALIDITY_MILLIS = 10000L * 24L * 60L * 60L * 1000L;

    public final PrivateKey privateKey;
    public final X509Certificate certificate;

    private SigningIdentity(PrivateKey privateKey, X509Certificate certificate) {
        this.privateKey = privateKey;
        this.certificate = certificate;
    }

    /** Loads the existing identity from {@code dir} or generates one on first use. */
    public static SigningIdentity loadOrCreate(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path keystorePath = dir.resolve(KEYSTORE_NAME);
        Path passwordPath = dir.resolve(PASSWORD_NAME);

        if (Files.exists(keystorePath)) {
            if (!Files.exists(passwordPath)) {
                throw new PatchException("signing password file is missing; cannot load " + keystorePath);
            }
            char[] password = new String(Files.readAllBytes(passwordPath), StandardCharsets.UTF_8).trim().toCharArray();
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(keystorePath)) {
                keyStore.load(in, password);
            }
            KeyStore.Entry entry = keyStore.getEntry(KEY_ALIAS, new KeyStore.PasswordProtection(password));
            if (!(entry instanceof KeyStore.PrivateKeyEntry)) {
                throw new PatchException("signing key '" + KEY_ALIAS + "' not found in keystore");
            }
            KeyStore.PrivateKeyEntry privateEntry = (KeyStore.PrivateKeyEntry) entry;
            Certificate cert = privateEntry.getCertificate();
            if (!(cert instanceof X509Certificate)) {
                throw new PatchException("signing certificate is not X.509");
            }
            return new SigningIdentity(privateEntry.getPrivateKey(), (X509Certificate) cert);
        }

        char[] password = randomPassword();
        SecureRandom random = new SecureRandom();
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(KEY_SIZE, random);
        KeyPair pair = generator.generateKeyPair();
        X509Certificate certificate = generateCertificate(pair, random);

        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry(KEY_ALIAS, pair.getPrivate(), password, new Certificate[]{certificate});

        // Write the keystore first, then the password file, using temp files so
        // an interrupted first run never leaves a half-written identity.
        Path tmpKeystore = dir.resolve(KEYSTORE_NAME + ".tmp");
        Path tmpPassword = dir.resolve(PASSWORD_NAME + ".tmp");
        try (OutputStream out = Files.newOutputStream(tmpKeystore)) {
            keyStore.store(out, password);
        }
        Files.write(tmpPassword, new String(password).getBytes(StandardCharsets.UTF_8));
        Files.move(tmpKeystore, keystorePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        Files.move(tmpPassword, passwordPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return new SigningIdentity(pair.getPrivate(), certificate);
    }

    private static char[] randomPassword() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString().toCharArray();
    }

    private static X509Certificate generateCertificate(KeyPair pair, SecureRandom random) throws Exception {
        X500Name subject = new X500Name("CN=SurfLoader, OU=Mods, O=SurfLoader, C=US");
        BigInteger serial = new BigInteger(64, random).abs();
        if (serial.signum() == 0) {
            serial = BigInteger.ONE;
        }
        long now = System.currentTimeMillis();
        Date notBefore = new Date(now - 24L * 60L * 60L * 1000L);
        Date notAfter = new Date(now + VALIDITY_MILLIS);

        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                subject, serial, notBefore, notAfter, subject, pair.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        builder.addExtension(Extension.keyUsage, true,
                new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));

        // Use the platform-default JCA signature provider: on Android the
        // built-in "BC" provider is a repackaged BouncyCastle and registering
        // another provider named "BC" would be ignored.
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(pair.getPrivate());
        return new JcaX509CertificateConverter().getCertificate(builder.build(signer));
    }
}
