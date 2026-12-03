package net.sculknet.sculklink.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.mojang.FriendModels.FriendData;
import net.sculknet.sculklink.mojang.FriendModels.FriendDto;
import net.sculknet.sculklink.mojang.FriendsManager;

public final class FriendsIconButton extends Button {
    private static final int SPRITE_SIZE = 15;
    private static final ResourceLocation FRIENDS_SPRITE = ResourceLocation.withDefaultNamespace("friends/friends");
    private static final ResourceLocation FRIENDS_SPRITE_FILE = ResourceLocation.withDefaultNamespace("textures/gui/sprites/friends/friends.png");
    private static final ResourceLocation STEVE_SKIN = ResourceLocation.withDefaultNamespace("textures/entity/player/wide/steve.png");
    private static final ResourceLocation ALEX_SKIN = ResourceLocation.withDefaultNamespace("textures/entity/player/slim/alex.png");
    private static final ResourceLocation UNSEEN_NOTIFICATION = ResourceLocation.withDefaultNamespace("icon/unseen_notification");
    private static final ResourceLocation[] NOTIFICATION_ICONS = {
        ResourceLocation.withDefaultNamespace("notification/1"),
        ResourceLocation.withDefaultNamespace("notification/2"),
        ResourceLocation.withDefaultNamespace("notification/3"),
        ResourceLocation.withDefaultNamespace("notification/4"),
        ResourceLocation.withDefaultNamespace("notification/5"),
        ResourceLocation.withDefaultNamespace("notification/more")
    };

    public FriendsIconButton(int x, int y, OnPress onPress) {
        super(x, y, 20, 20, Component.empty(), onPress, DEFAULT_NARRATION);
        setTooltip(Tooltip.create(Component.translatable("sculklink.ui.friends")));
    }

    @Override
    protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.renderWidget(graphics, mouseX, mouseY, partialTick);

        if (Minecraft.getInstance().getResourceManager().getResource(FRIENDS_SPRITE_FILE).isPresent()) {
            int sx = this.getX() + (this.getWidth() - SPRITE_SIZE) / 2;
            int sy = this.getY() + (this.getHeight() - SPRITE_SIZE) / 2;
            graphics.blitSprite(FRIENDS_SPRITE, sx, sy, SPRITE_SIZE, SPRITE_SIZE);
        } else {
            PlayerFaceRenderer.draw(graphics, STEVE_SKIN, this.getX() + 8, this.getY() + 4, 8);
            PlayerFaceRenderer.draw(graphics, ALEX_SKIN, this.getX() + 4, this.getY() + 8, 8);
        }

        int incoming = incomingRequestCount();
        if (incoming > 0) {
            ResourceLocation badge = NOTIFICATION_ICONS[Math.min(incoming, NOTIFICATION_ICONS.length) - 1];
            graphics.blitSprite(badge, this.getX() + this.getWidth() - 5, this.getY() - 3, 8, 8);
        } else if (hasJoinableFriend()) {
            graphics.blitSprite(UNSEEN_NOTIFICATION, this.getX() + this.getWidth() - 5, this.getY() - 3, 8, 8);
        }
    }

    private static int incomingRequestCount() {
        FriendsManager manager = SculkLink.getFriendsManager();
        return manager == null ? 0 : manager.getFriendData().incomingRequests().size();
    }

    private static boolean hasJoinableFriend() {
        FriendsManager manager = SculkLink.getFriendsManager();
        if (manager == null) {
            return false;
        }
        FriendData data = manager.getFriendData();
        for (FriendDto friend : data.friends()) {
            if (manager.getPresence(friend.profileId()).isJoinable()) {
                return true;
            }
        }
        return false;
    }
}
