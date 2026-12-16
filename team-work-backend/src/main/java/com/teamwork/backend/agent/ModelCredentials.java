package com.teamwork.backend.agent;

import com.teamwork.backend.common.ApiException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

@Component
class ModelCredentials {
    private static final int NONCE_BYTES = 12;
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    ModelCredentials(ModelMasterKey masterKey) {
        key = decode(masterKey.value());
    }

    boolean ready() {
        return key != null;
    }

    String encrypt(String secret, String context) {
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            byte[] ciphertext = cipher(Cipher.ENCRYPT_MODE, nonce, context)
                    .doFinal(secret.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + ciphertext.length)
                    .put(nonce).put(ciphertext).array());
        } catch (GeneralSecurityException failure) {
            throw unavailable();
        }
    }

    String decrypt(String stored, String context) {
        if (stored == null) {
            return "";
        }
        try {
            ByteBuffer data = ByteBuffer.wrap(Base64.getDecoder().decode(stored));
            if (data.remaining() < NONCE_BYTES + 16) {
                throw unavailable();
            }
            byte[] nonce = new byte[NONCE_BYTES];
            data.get(nonce);
            return new String(cipher(Cipher.DECRYPT_MODE, nonce, context).doFinal(data.array(),
                    NONCE_BYTES, data.remaining()), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            throw unavailable();
        }
    }

    private Cipher cipher(int mode, byte[] nonce, String context) throws GeneralSecurityException {
        if (!ready()) {
            throw unavailable();
        }
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    private static SecretKeySpec decode(String encoded) {
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded == null ? "" : encoded.strip());
            return bytes.length == 32 ? new SecretKeySpec(bytes, "AES") : null;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private static ApiException unavailable() {
        return new ApiException(409, "模型密钥不可用，请检查主密钥或重新填写 API Key");
    }
}
