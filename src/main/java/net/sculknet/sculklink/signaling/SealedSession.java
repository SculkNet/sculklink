package net.sculknet.sculklink.signaling;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Optional;
import java.util.UUID;

public final class SealedSession {
    private static final int TAG_BITS = 128;

    private final String sid;
    private final UUID local;
    private final UUID peer;
    private final SecretKeySpec sendKey;
    private final SecretKeySpec receiveKey;
    private long sent;
    private long received;

    SealedSession(String sid, UUID local, UUID peer, byte[] sendKey, byte[] receiveKey) {
        this.sid = sid;
        this.local = local;
        this.peer = peer;
        this.sendKey = new SecretKeySpec(sendKey, "AES");
        this.receiveKey = new SecretKeySpec(receiveKey, "AES");
    }

    public synchronized PeerMessage.Sealed seal(SealedPayload payload) {
        byte[] plaintext = payload.encode().getBytes(StandardCharsets.UTF_8);
        long seq = ++sent;
        byte[] iv = HandshakeCrypto.randomBytes(PeerMessage.IV_BYTES);
        try {
            byte[] ciphertext = cipher(Cipher.ENCRYPT_MODE, sendKey, iv, local, peer, seq).doFinal(plaintext);
            return new PeerMessage.Sealed(sid, seq, iv, ciphertext);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not encrypt a signaling message", e);
        }
    }

    /** Only an authentic message advances the sequence, even if its payload does not decode. */
    public synchronized Optional<SealedPayload> open(PeerMessage.Sealed message) {
        if (!sid.equals(message.sid()) || message.seq() <= received) {
            return Optional.empty();
        }
        try {
            byte[] plaintext = cipher(Cipher.DECRYPT_MODE, receiveKey, message.iv(), peer, local, message.seq())
                .doFinal(message.ct());
            received = message.seq();
            return Optional.of(SealedPayload.decode(new String(plaintext, StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private Cipher cipher(int mode, SecretKeySpec key, byte[] iv, UUID from, UUID to, long seq)
        throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD(("sculklink-v2|" + sid + "|" + from + "|" + to + "|" + seq).getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
