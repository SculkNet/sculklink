package net.sculknet.sculklink.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.client.gui.components.toasts.Toast;
import net.minecraft.client.gui.components.toasts.ToastComponent;
import net.minecraft.client.resources.PlayerSkin;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.FormattedCharSequence;

import java.util.List;
import java.util.UUID;

public final class SculkFriendToast implements Toast {
    private static final ResourceLocation BACKGROUND_SPRITE = ResourceLocation.withDefaultNamespace("friends/toast_background");
    private static final ResourceLocation BACKGROUND_FILE = ResourceLocation.withDefaultNamespace("textures/gui/sprites/friends/toast_background.png");
    private static final int FACE_SIZE = 20;
    private static final int TEXT_LEFT_WITH_FACE = 30;
    private static final int TEXT_LEFT_NO_FACE = 7;
    private static final int PADDING_TOP = 7;
    private static final int PADDING_BOTTOM = 3;
    private static final int LINE_SPACING = 11;
    private static final int WIDTH = 160;
    private static final long DISPLAY_TIME_MS = 5000L;

    private final UUID playerUuid;
    private final String playerName;
    private final List<FormattedCharSequence> lines;

    private SculkFriendToast(Font font, UUID playerUuid, String playerName, Component message) {
        this.playerUuid = playerUuid;
        this.playerName = playerName;
        int textLeft = playerUuid != null ? TEXT_LEFT_WITH_FACE : TEXT_LEFT_NO_FACE;
        this.lines = font.split(message, WIDTH - textLeft - 4);
    }

    public static void show(UUID playerUuid, String playerName, Component message) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.font == null) {
            return;
        }
        mc.execute(() -> mc.getToasts().addToast(new SculkFriendToast(mc.font, playerUuid, playerName, message)));
    }

    public static void showRequestSent(String targetName) {
        show(null, targetName, Component.translatable("sculklink.toast.request_sent", targetName));
    }

    public static void showRequestReceived(UUID uuid, String name) {
        show(uuid, name, Component.translatable("sculklink.toast.request_received", name));
    }

    public static void showRequestAccepted(UUID uuid, String name) {
        show(uuid, name, Component.translatable("sculklink.toast.request_accepted", name));
    }

    public static void showFriendAdded(UUID uuid, String name) {
        show(uuid, name, Component.translatable("sculklink.toast.friend_added", name));
    }

    public static void showFriendRemoved(UUID uuid, String name) {
        show(uuid, name, Component.translatable("sculklink.toast.friend_removed", name));
    }

    private int contentHeight() {
        return Math.max(this.lines.size(), 2) * LINE_SPACING;
    }

    @Override
    public int width() {
        return WIDTH;
    }

    @Override
    public int height() {
        return PADDING_TOP + contentHeight() + PADDING_BOTTOM;
    }

    @Override
    public Visibility render(GuiGraphics graphics, ToastComponent toastComponent, long timeSinceLastVisible) {
        Minecraft mc = toastComponent.getMinecraft();
        int h = height();
        if (mc.getResourceManager().getResource(BACKGROUND_FILE).isPresent()) {
            graphics.blitSprite(BACKGROUND_SPRITE, 0, 0, WIDTH, h);
        } else {
            graphics.fill(0, 0, WIDTH, h, 0xFF000000);
            graphics.fill(1, 1, WIDTH - 1, h - 1, 0xFFC6C6C6);
            graphics.fill(3, 3, WIDTH - 3, h - 3, 0xFF2B2B2B);
        }

        int textLeft;
        if (playerUuid != null) {
            PlayerSkin skin = FriendSkinCache.resolve(playerUuid, playerName);
            PlayerFaceRenderer.draw(graphics, skin, 6, 6, FACE_SIZE);
            textLeft = TEXT_LEFT_WITH_FACE;
        } else {
            textLeft = TEXT_LEFT_NO_FACE;
        }

        int totalTextHeight = lines.size() * LINE_SPACING;
        int textTop = PADDING_TOP + (contentHeight() - totalTextHeight) / 2;
        for (int i = 0; i < lines.size(); i++) {
            graphics.drawString(mc.font, lines.get(i), textLeft, textTop + i * LINE_SPACING, 0xFFFFFF, false);
        }

        return timeSinceLastVisible >= DISPLAY_TIME_MS * toastComponent.getNotificationDisplayTimeMultiplier()
            ? Visibility.HIDE
            : Visibility.SHOW;
    }
}
