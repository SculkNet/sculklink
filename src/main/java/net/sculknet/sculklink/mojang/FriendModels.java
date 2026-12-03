package net.sculknet.sculklink.mojang;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class FriendModels {
    private FriendModels() {
    }

    public record FriendDto(UUID profileId, String name) {
    }

    public record FriendData(
        List<FriendDto> friends,
        List<FriendDto> incomingRequests,
        List<FriendDto> outgoingRequests
    ) {
        public static FriendData empty() {
            return new FriendData(List.of(), List.of(), List.of());
        }
    }

    public enum PresenceStatus {
        ONLINE("sculklink.ui.status.online"),
        PLAYING_OFFLINE("sculklink.ui.status.playing_offline"),
        PLAYING_REALMS("sculklink.ui.status.playing_realms"),
        PLAYING_SERVER("sculklink.ui.status.playing_server"),
        PLAYING_HOSTED_SERVER("sculklink.ui.status.playing_hosted_server"),
        OFFLINE("sculklink.ui.status.offline");

        private final String translationKey;

        PresenceStatus(String translationKey) {
            this.translationKey = translationKey;
        }

        public String translationKey() {
            return translationKey;
        }

        public boolean isJoinable() {
            return this == PLAYING_HOSTED_SERVER;
        }

        public static PresenceStatus parse(String raw) {
            if (raw == null) {
                return OFFLINE;
            }
            try {
                return valueOf(raw.toUpperCase());
            } catch (IllegalArgumentException e) {
                return OFFLINE;
            }
        }
    }

    public record PresenceStatusDto(
        UUID profileId,
        UUID pmid,
        PresenceStatus status,
        Instant lastUpdated
    ) {
    }

    public enum FriendUpdateType {
        ADD,
        REMOVE,
        ACCEPT,
        REJECT
    }

    public record FriendUpdate(FriendDto friendDto, FriendUpdateType updateType) {
    }

    public enum ActionResult {
        SUCCESS,
        UNKNOWN_PROFILE,
        CANNOT_ADD_SELF,
        RATE_LIMITED,
        UNAUTHORIZED,
        NETWORK_ERROR
    }
}
