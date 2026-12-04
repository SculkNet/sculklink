package net.sculknet.sculklink.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

final class FriendsSprites {
    static final ResourceLocation SEND = ResourceLocation.withDefaultNamespace("friends/send_request");
    static final ResourceLocation REMOVE = ResourceLocation.withDefaultNamespace("friends/remove");
    static final ResourceLocation CANCEL = ResourceLocation.withDefaultNamespace("friends/cancel");
    static final ResourceLocation ACCEPT = ResourceLocation.withDefaultNamespace("friends/accept");
    static final ResourceLocation ACCEPT_HL = ResourceLocation.withDefaultNamespace("friends/accept_highlighted");
    static final ResourceLocation REJECT = ResourceLocation.withDefaultNamespace("friends/reject");
    static final ResourceLocation REJECT_HL = ResourceLocation.withDefaultNamespace("friends/reject_highlighted");
    static final ResourceLocation ILLUSTRATION = ResourceLocation.withDefaultNamespace("friends/illustrations_00");
    static final ResourceLocation BACKGROUND = ResourceLocation.withDefaultNamespace("friends/background");
    static final ResourceLocation SEPARATOR = ResourceLocation.withDefaultNamespace("friends/list_separator_top");
    static final ResourceLocation BUTTON = ResourceLocation.withDefaultNamespace("friends/button");
    static final ResourceLocation BUTTON_HL = ResourceLocation.withDefaultNamespace("friends/button_highlighted");
    static final ResourceLocation BUTTON_DISABLED = ResourceLocation.withDefaultNamespace("friends/button_disabled");
    static final ResourceLocation LOADING = ResourceLocation.withDefaultNamespace("friends/loading");
    static final ResourceLocation SCROLLER = ResourceLocation.withDefaultNamespace("widget/scroller");
    static final ResourceLocation SCROLLER_BG = ResourceLocation.withDefaultNamespace("widget/scroller_background");

    private FriendsSprites() {
    }

    static boolean hasSprite(ResourceLocation spriteId) {
        ResourceLocation texturePath = ResourceLocation.fromNamespaceAndPath(
            spriteId.getNamespace(),
            "textures/gui/sprites/" + spriteId.getPath() + ".png"
        );
        return Minecraft.getInstance().getResourceManager().getResource(texturePath).isPresent();
    }

    static final class SpriteButton extends Button {
        private final ResourceLocation sprite;
        private final ResourceLocation highlightedSprite;
        private final int spriteW;
        private final int spriteH;
        boolean loading;

        SpriteButton(
            int x, int y, int width, int height,
            ResourceLocation sprite, ResourceLocation highlightedSprite,
            int spriteW, int spriteH,
            Component fallbackText, Component tooltip, OnPress onPress
        ) {
            super(x, y, width, height, hasSprite(sprite) ? Component.empty() : fallbackText, onPress, DEFAULT_NARRATION);
            this.sprite = sprite;
            this.highlightedSprite = highlightedSprite;
            this.spriteW = spriteW;
            this.spriteH = spriteH;
            setTooltip(Tooltip.create(tooltip));
        }

        @Override
        protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
            if (hasSprite(BUTTON)) {
                ResourceLocation bg = !this.active && hasSprite(BUTTON_DISABLED)
                    ? BUTTON_DISABLED
                    : (this.isHoveredOrFocused() && hasSprite(BUTTON_HL) ? BUTTON_HL : BUTTON);
                graphics.blitSprite(bg, this.getX(), this.getY(), this.getWidth(), this.getHeight());
            } else {
                super.renderWidget(graphics, mouseX, mouseY, partialTick);
            }

            if (loading && hasSprite(LOADING)) {
                int sx = this.getX() + (this.getWidth() - 5) / 2;
                int sy = this.getY() + (this.getHeight() - 6) / 2;
                graphics.blitSprite(LOADING, sx, sy, 5, 6);
                return;
            }

            if (hasSprite(sprite)) {
                ResourceLocation chosen = (this.isHoveredOrFocused() && highlightedSprite != null && hasSprite(highlightedSprite))
                    ? highlightedSprite
                    : sprite;
                int sx = this.getX() + (this.getWidth() - spriteW) / 2;
                int sy = this.getY() + (this.getHeight() - spriteH) / 2;
                graphics.blitSprite(chosen, sx, sy, spriteW, spriteH);
            }
        }
    }
}
