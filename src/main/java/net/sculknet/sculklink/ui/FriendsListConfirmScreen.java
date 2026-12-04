package net.sculknet.sculklink.ui;

import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.FormattedCharSequence;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.mojang.FriendModels.ActionResult;

import java.util.List;

public final class FriendsListConfirmScreen extends Screen {
    private static final ResourceLocation BACKGROUND_SPRITE = ResourceLocation.withDefaultNamespace("friends/background_dark");
    private static final ResourceLocation BACKGROUND_FILE = ResourceLocation.withDefaultNamespace("textures/gui/sprites/friends/background_dark.png");
    private static final String SAFETY_URL = "https://aka.ms/MCMultiplayerHelp";
    private static final int PANEL_PADDING = 10;
    private static final int BG_BORDER_WIDTH = 8;

    private final Screen parent;
    private final Runnable onEnabled;

    private int contentWidth;
    private int contentHeight;
    private int contentLeft;
    private int contentTop;
    private Button turnOnButton;
    private Button turnOffButton;
    private List<FormattedCharSequence> introLines = List.of();
    private int linkLeft;
    private int linkTop;
    private int linkRight;
    private int linkBottom;

    public FriendsListConfirmScreen(Screen parent, Runnable onEnabled) {
        super(Component.translatable("sculklink.ui.friends.confirm.title"));
        this.parent = parent;
        this.onEnabled = onEnabled;
    }

    @Override
    protected void init() {
        this.contentWidth = Math.max(220, Math.min(300, this.width - 140));
        this.introLines = this.font.split(
            Component.translatable("sculklink.ui.friends.confirm.intro"),
            this.contentWidth
        );
        this.contentHeight = 16 + introLines.size() * 11 + 8 + 22 + 14 + 20;
        this.contentLeft = (this.width - this.contentWidth) / 2;
        this.contentTop = (this.height - this.contentHeight) / 2;

        int buttonWidth = 100;
        int gap = 8;
        int buttonsX = this.width / 2 - (buttonWidth * 2 + gap) / 2;
        int buttonsY = this.contentTop + this.contentHeight - 20;

        this.turnOnButton = addRenderableWidget(Button.builder(Component.translatable("sculklink.ui.friends.confirm.turn_on"), b -> onTurnOn())
            .bounds(buttonsX, buttonsY, buttonWidth, 20)
            .build());
        this.turnOffButton = addRenderableWidget(Button.builder(Component.translatable("sculklink.ui.friends.confirm.turn_off"), b -> onClose())
            .bounds(buttonsX + buttonWidth + gap, buttonsY, buttonWidth, 20)
            .build());
    }

    private void onTurnOn() {
        if (turnOnButton != null) {
            turnOnButton.active = false;
        }
        if (turnOffButton != null) {
            turnOffButton.active = false;
        }
        SculkLink.getFriendsManager().enableFriendsAsync().thenAccept(result ->
            Minecraft.getInstance().execute(() -> {
                if (result == ActionResult.SUCCESS) {
                    onEnabled.run();
                } else {
                    SculkFriendToast.show(null, "", Component.translatable("sculklink.ui.friends.confirm.error"));
                    onClose();
                }
            })
        );
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0 && mouseX >= linkLeft && mouseX <= linkRight && mouseY >= linkTop && mouseY <= linkBottom) {
            if (this.minecraft != null) {
                this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
            }
            Util.getPlatform().openUri(SAFETY_URL);
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        if (parent != null) {
            parent.render(graphics, -1, -1, partialTick);
            graphics.flush();
        }
        this.renderBlurredBackground(partialTick);
        graphics.fill(0, 0, this.width, this.height, 0x33000000);

        int bx = contentLeft - PANEL_PADDING - BG_BORDER_WIDTH;
        int by = contentTop - PANEL_PADDING - BG_BORDER_WIDTH;
        int bw = contentWidth + PANEL_PADDING * 2 + BG_BORDER_WIDTH * 2 + 1;
        int bh = contentHeight + PANEL_PADDING * 2 + BG_BORDER_WIDTH * 2 + 1;
        if (this.minecraft != null && this.minecraft.getResourceManager().getResource(BACKGROUND_FILE).isPresent()) {
            graphics.blitSprite(BACKGROUND_SPRITE, bx, by, bw, bh);
        } else {
            graphics.fill(bx, by, bx + bw, by + bh, 0xFF000000);
            graphics.fill(bx + 1, by + 1, bx + bw - 1, by + bh - 1, 0xFFC6C6C6);
            graphics.fill(bx + 4, by + 4, bx + bw - 4, by + bh - 4, 0xFF202020);
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);

        int centerX = this.width / 2;
        int y = contentTop;
        graphics.drawCenteredString(this.font, this.title, centerX, y, 0xFFFFFF);
        y += 16;

        for (FormattedCharSequence line : introLines) {
            graphics.drawCenteredString(this.font, line, centerX, y, 0xFFFFFF);
            y += 11;
        }
        y += 8;

        graphics.drawCenteredString(this.font, Component.translatable("sculklink.ui.friends.confirm.safety_prefix"), centerX, y, 0xA0A0A0);
        y += 11;
        Component linkComp = Component.translatable("sculklink.ui.friends.safety_link").withStyle(ChatFormatting.UNDERLINE);
        int lw = this.font.width(linkComp);
        linkLeft = centerX - lw / 2;
        linkRight = centerX + lw / 2;
        linkTop = y;
        linkBottom = y + 10;
        boolean hovered = mouseX >= linkLeft && mouseX <= linkRight && mouseY >= linkTop && mouseY <= linkBottom;
        graphics.drawCenteredString(this.font, linkComp, centerX, y, hovered ? 0xFFFFFF : 0xA0A0A0);
    }

    @Override
    public void resize(Minecraft minecraft, int width, int height) {
        if (parent != null) {
            parent.resize(minecraft, width, height);
        }
        super.resize(minecraft, width, height);
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) {
            this.minecraft.setScreen(parent);
        }
    }
}
