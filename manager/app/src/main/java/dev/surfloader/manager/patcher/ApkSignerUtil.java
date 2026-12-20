package dev.surfloader.manager.patcher;

import com.android.apksig.ApkSigner;

import java.io.File;
import java.util.Collections;

/** Thin wrapper around Google's apksig library (v1 + v2 + v3 signing). */
public final class ApkSignerUtil {
    private ApkSignerUtil() {
    }

    public static void sign(File inputApk, File outputApk, SigningIdentity identity) throws PatchException {
        try {
            ApkSigner.SignerConfig signerConfig = new ApkSigner.SignerConfig.Builder(
                    "SurfLoader", identity.privateKey, Collections.singletonList(identity.certificate)).build();
            ApkSigner signer = new ApkSigner.Builder(Collections.singletonList(signerConfig))
                    .setInputApk(inputApk)
                    .setOutputApk(outputApk)
                    .setV1SigningEnabled(true)
                    .setV2SigningEnabled(true)
                    .setV3SigningEnabled(true)
                    .build();
            signer.sign();
        } catch (Exception e) {
            throw new PatchException("Signing failed: " + e.getMessage(), e);
        }
    }
}
