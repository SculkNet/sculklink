package net.sculknet.sculklink.signaling;

import net.minecraft.client.Minecraft;
import net.minecraft.util.SignatureValidator;
import net.minecraft.world.entity.player.ProfileKeyPair;
import net.minecraft.world.entity.player.ProfilePublicKey;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.api.SculkLinkException;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

public final class ProfileIdentity {
    private static final String SIGNATURE_ALGORITHM = "SHA256withRSA";
    private static final Duration EXPIRY_MARGIN = Duration.ofMinutes(5);
    private static final Duration REFRESH_RETRY = Duration.ofMinutes(1);
    private static final long PREPARE_TIMEOUT_SECONDS = 15;
    private static final String NO_KEY_MESSAGE =
        "This account has no Mojang profile key, so SculkLink online play is not available";

    public record Certificate(long expiresAt, byte[] publicKey, byte[] keySignature) {
    }

    public static final class Signer {
        private final UUID profileId;
        private final ProfileKeyPair keyPair;
        private final Instant created = Instant.now();

        private Signer(UUID profileId, ProfileKeyPair keyPair) {
            this.profileId = profileId;
            this.keyPair = keyPair;
        }

        public UUID profileId() {
            return profileId;
        }

        public Certificate certificate() {
            ProfilePublicKey.Data data = keyPair.publicKey().data();
            return new Certificate(data.expiresAt().toEpochMilli(), data.key().getEncoded(), data.keySignature().clone());
        }

        public byte[] sign(byte[] bytes) {
            try {
                Signature signature = Signature.getInstance(SIGNATURE_ALGORITHM);
                signature.initSign(keyPair.privateKey());
                signature.update(bytes);
                return signature.sign();
            } catch (Exception e) {
                throw new IllegalStateException("Could not sign with the profile key", e);
            }
        }

        private boolean isCurrent(UUID localProfileId) {
            if (!profileId.equals(localProfileId)) {
                return false;
            }
            Instant now = Instant.now();
            if (!keyPair.publicKey().data().expiresAt().isAfter(now)) {
                return false;
            }
            boolean due = keyPair.dueRefresh() || keyPair.publicKey().data().expiresAt().isBefore(now.plus(EXPIRY_MARGIN));
            // A refresh that gave no new key keeps the old one until the next try.
            return !due || created.isAfter(now.minus(REFRESH_RETRY));
        }
    }

    private final Supplier<UUID> localProfileIdSupplier;
    private final AtomicBoolean warned = new AtomicBoolean();
    private Signer cached;
    private CompletableFuture<Signer> inFlight;

    public ProfileIdentity(Supplier<UUID> localProfileIdSupplier) {
        this.localProfileIdSupplier = localProfileIdSupplier;
    }

    public synchronized CompletableFuture<Signer> prepare() {
        UUID profileId = localProfileIdSupplier.get();
        Minecraft mc = Minecraft.getInstance();
        if (profileId == null || mc == null) {
            return CompletableFuture.failedFuture(
                new SculkLinkException(SculkLinkException.Reason.NOT_SIGNED_IN, "No signed-in Minecraft account"));
        }
        if (cached != null && cached.isCurrent(profileId)) {
            return CompletableFuture.completedFuture(cached);
        }
        if (inFlight != null && !inFlight.isDone()) {
            return inFlight;
        }
        CompletableFuture<Optional<ProfileKeyPair>> fetch = new CompletableFuture<>();
        CompletableFuture<Signer> result = fetch
            .orTimeout(PREPARE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .handle((pair, err) -> accept(profileId, pair, err));
        inFlight = result;
        // The vanilla key pair manager is not thread-safe.
        mc.execute(() -> {
            try {
                mc.getProfileKeyPairManager().prepareKeyPair().whenComplete((pair, err) -> {
                    if (err != null) {
                        fetch.completeExceptionally(err);
                    } else {
                        fetch.complete(pair);
                    }
                });
            } catch (RuntimeException e) {
                fetch.completeExceptionally(e);
            }
        });
        return result;
    }

    private Signer accept(UUID profileId, Optional<ProfileKeyPair> pair, Throwable error) {
        if (error == null && pair != null && pair.isPresent() && !pair.get().publicKey().data().hasExpired()) {
            Signer signer = new Signer(profileId, pair.get());
            synchronized (this) {
                cached = signer;
            }
            return signer;
        }
        if (warned.compareAndSet(false, true)) {
            SculkLink.LOGGER.warn(NO_KEY_MESSAGE);
        }
        throw new SculkLinkException(SculkLinkException.Reason.NOT_SIGNED_IN, NO_KEY_MESSAGE, error);
    }

    /** Fails closed when the Mojang keys are not available. */
    public boolean verify(UUID profileId, Certificate certificate, byte[] data, byte[] signature) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || profileId == null || !mc.canValidateProfileKeys()) {
                return false;
            }
            SignatureValidator validator = mc.getProfileKeySignatureValidator();
            if (validator == null) {
                return false;
            }
            PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(certificate.publicKey()));
            ProfilePublicKey.Data keyData = new ProfilePublicKey.Data(
                Instant.ofEpochMilli(certificate.expiresAt()), key, certificate.keySignature());
            ProfilePublicKey.createValidated(validator, profileId, keyData);
            if (keyData.hasExpired()) {
                return false;
            }
            Signature verifier = Signature.getInstance(SIGNATURE_ALGORITHM);
            verifier.initVerify(key);
            verifier.update(data);
            return verifier.verify(signature);
        } catch (Exception e) {
            SculkLink.LOGGER.debug("Rejected a profile certificate for {}: {}", profileId, e.getClass().getSimpleName());
            return false;
        }
    }
}
