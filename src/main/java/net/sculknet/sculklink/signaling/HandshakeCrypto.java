package net.sculknet.sculklink.signaling;

import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.UUID;

public final class HandshakeCrypto {
    private static final SecureRandom RANDOM = new SecureRandom();

    private HandshakeCrypto() {
    }

    public static String randomId() {
        return WireFields.encodeId(randomBytes(16));
    }

    public static byte[] randomNonce() {
        return randomBytes(PeerMessage.NONCE_BYTES);
    }

    static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    public static KeyPair newEphemeral() {
        try {
            return KeyPairGenerator.getInstance("X25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("X25519 is not available", e);
        }
    }

    public static byte[] transcript(
        String sid,
        UUID guest,
        UUID host,
        byte[] guestEph,
        byte[] guestNonce,
        byte[] hostEph,
        byte[] hostNonce
    ) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] field : new byte[][]{
            utf8("sculklink-join-v2"), utf8(sid), uuidBytes(guest), uuidBytes(host),
            guestEph, guestNonce, hostEph, hostNonce
        }) {
            out.writeBytes(ByteBuffer.allocate(4).putInt(field.length).array());
            out.writeBytes(field);
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(out.toByteArray());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    public static byte[] hostSignedData(byte[] transcript) {
        return concat(utf8("sculklink-join-v2-host"), transcript);
    }

    public static byte[] guestSignedData(byte[] transcript) {
        return concat(utf8("sculklink-join-v2-guest"), transcript);
    }

    public static SealedSession hostSession(
        PrivateKey ephemeral, byte[] guestEph, byte[] transcript, String sid, UUID host, UUID guest
    ) throws GeneralSecurityException {
        byte[] prk = extract(ephemeral, guestEph, transcript);
        return new SealedSession(sid, host, guest, hostToGuestKey(prk), guestToHostKey(prk));
    }

    public static SealedSession guestSession(
        PrivateKey ephemeral, byte[] hostEph, byte[] transcript, String sid, UUID guest, UUID host
    ) throws GeneralSecurityException {
        byte[] prk = extract(ephemeral, hostEph, transcript);
        return new SealedSession(sid, guest, host, guestToHostKey(prk), hostToGuestKey(prk));
    }

    private static byte[] extract(PrivateKey ephemeral, byte[] peerEph, byte[] transcript) throws GeneralSecurityException {
        PublicKey peer = KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(peerEph));
        if (!Arrays.equals(peer.getEncoded(), peerEph)) {
            throw new GeneralSecurityException("X25519 key is not in its canonical form");
        }
        KeyAgreement agreement = KeyAgreement.getInstance("X25519");
        agreement.init(ephemeral);
        agreement.doPhase(peer, true);
        return hmac(transcript, agreement.generateSecret());
    }

    private static byte[] guestToHostKey(byte[] prk) throws GeneralSecurityException {
        return expand(prk, "sculklink-v2 guest to host");
    }

    private static byte[] hostToGuestKey(byte[] prk) throws GeneralSecurityException {
        return expand(prk, "sculklink-v2 host to guest");
    }

    private static byte[] expand(byte[] prk, String info) throws GeneralSecurityException {
        return hmac(prk, concat(utf8(info), new byte[]{1}));
    }

    private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static byte[] uuidBytes(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] result = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }
}
