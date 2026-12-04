package net.sculknet.sculklink.ui;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.mojang.FriendModels.FriendData;
import net.sculknet.sculklink.mojang.FriendModels.FriendDto;

import java.util.function.Consumer;

final class AddFriendWidget {
    static final int INPUT_TOP_PADDING = 3;
    static final int INPUT_SPACING = 3;
    static final int ADD_BUTTON_SIZE = 20;
    static final int PROFILE_NAME_MARGIN = 6;
    static final int PROFILE_NAME_HEIGHT = 9;
    static final int SEPARATOR_PADDING = 4;
    static final int SEPARATOR_HEIGHT = 2;
    static final int TOTAL_HEIGHT =
        INPUT_TOP_PADDING + ADD_BUTTON_SIZE + PROFILE_NAME_MARGIN + PROFILE_NAME_HEIGHT + SEPARATOR_PADDING + SEPARATOR_HEIGHT;

    private static final int COLOR_GRAY = 0xFFA0A0A0;

    private final Font font;
    private final int contentLeft;
    private final int contentTop;
    private final int overlayWidth;
    private final int windowMargin;
    private final EditBox input;
    private final FriendsSprites.SpriteButton sendButton;

    private int profileNameLeft = -1;
    private int profileNameTop = -1;
    private int profileNameRight = -1;
    private int profileNameBottom = -1;

    AddFriendWidget(
        Font font,
        int contentLeft,
        int contentTop,
        int overlayWidth,
        int windowMargin,
        Runnable onSubmit,
        Consumer<AbstractWidget> widgetRegistrar
    ) {
        this.font = font;
        this.contentLeft = contentLeft;
        this.contentTop = contentTop;
        this.overlayWidth = overlayWidth;
        this.windowMargin = windowMargin;

        int editBoxWidth = overlayWidth - ADD_BUTTON_SIZE - INPUT_SPACING - windowMargin * 2;
        int inputX = contentLeft + windowMargin;
        int inputY = contentTop + INPUT_TOP_PADDING;

        this.input = new EditBox(font, inputX, inputY, editBoxWidth, ADD_BUTTON_SIZE, Component.translatable("sculklink.ui.friends.add_placeholder"));
        this.input.setHint(Component.translatable("sculklink.ui.friends.add_placeholder"));
        this.input.setMaxLength(16);
        this.input.setResponder(v -> updateState(false));
        widgetRegistrar.accept(this.input);

        this.sendButton = new FriendsSprites.SpriteButton(
            inputX + editBoxWidth + INPUT_SPACING, inputY, ADD_BUTTON_SIZE, ADD_BUTTON_SIZE,
            FriendsSprites.SEND, null, 15, 15,
            Component.literal(">"),
            Component.translatable("sculklink.ui.friends.send_request.invalid"),
            b -> onSubmit.run()
        );
        widgetRegistrar.accept(this.sendButton);
        updateState(false);
    }

    void updateState(boolean actionInFlight) {
        String value = input.getValue();
        boolean nonBlank = value != null && !value.trim().isEmpty();
        boolean listReady = !SculkLink.getFriendsManager().isInitialLoading() && !actionInFlight;
        sendButton.active = nonBlank && listReady;
        sendButton.loading = actionInFlight;
        sendButton.setTooltip(Tooltip.create(Component.translatable(
            nonBlank ? "sculklink.ui.friends.send_request" : "sculklink.ui.friends.send_request.invalid"
        )));
    }

    boolean isFocused() {
        return input.isFocused();
    }

    boolean canSubmit() {
        return sendButton.active;
    }

    String getTrimmedInput() {
        return input.getValue().trim();
    }

    void clearInput() {
        input.setValue("");
    }

    Component validateInput(Minecraft mc, String name) {
        if (mc != null && mc.getUser() != null && mc.getUser().getName().equalsIgnoreCase(name)) {
            return Component.translatable("sculklink.ui.friends.error.self");
        }
        FriendData data = SculkLink.getFriendsManager().getFriendData();
        for (FriendDto f : data.friends()) {
            if (name.equalsIgnoreCase(f.name())) {
                return Component.translatable("sculklink.ui.friends.error.already_friend");
            }
        }
        for (FriendDto f : data.outgoingRequests()) {
            if (name.equalsIgnoreCase(f.name())) {
                return Component.translatable("sculklink.ui.friends.error.already_requested");
            }
        }
        for (FriendDto f : data.incomingRequests()) {
            if (name.equalsIgnoreCase(f.name())) {
                return Component.translatable("sculklink.ui.friends.error.already_requested");
            }
        }
        return null;
    }

    boolean handleProfileCopyClick(Minecraft mc, double mouseX, double mouseY, Runnable playClick) {
        if (mouseX >= profileNameLeft && mouseX <= profileNameRight
            && mouseY >= profileNameTop && mouseY <= profileNameBottom
            && mc != null && mc.getUser() != null) {
            playClick.run();
            mc.keyboardHandler.setClipboard(mc.getUser().getName());
            return true;
        }
        return false;
    }

    void render(GuiGraphics graphics, Minecraft mc, int mouseX, int mouseY) {
        String myName = mc != null && mc.getUser() != null ? mc.getUser().getName() : "Player";
        Component prefix = Component.translatable("sculklink.ui.friends.my_profile");
        int prefixX = contentLeft + windowMargin;
        int profileY = contentTop + INPUT_TOP_PADDING + ADD_BUTTON_SIZE + PROFILE_NAME_MARGIN;
        int prefixW = font.width(prefix);
        int nameW = font.width(myName);

        profileNameLeft = prefixX + prefixW;
        profileNameRight = profileNameLeft + nameW;
        profileNameTop = profileY;
        profileNameBottom = profileY + PROFILE_NAME_HEIGHT;
        boolean hoveringName = mouseX >= profileNameLeft && mouseX <= profileNameRight
            && mouseY >= profileNameTop && mouseY <= profileNameBottom;

        graphics.drawString(font, prefix, prefixX, profileY, COLOR_GRAY);
        Component nameComp = hoveringName
            ? Component.literal(myName).withStyle(ChatFormatting.WHITE, ChatFormatting.UNDERLINE)
            : Component.literal(myName).withStyle(ChatFormatting.WHITE);
        graphics.drawString(font, nameComp, profileNameLeft, profileY, 0xFFFFFF);
        if (hoveringName) {
            graphics.renderTooltip(font, Component.translatable("sculklink.ui.friends.copy_clipboard"), mouseX, mouseY);
        }

        // Separator sits strictly inside the 8 px frame border.
        int sepY = profileY + PROFILE_NAME_HEIGHT + SEPARATOR_PADDING;
        if (FriendsSprites.hasSprite(FriendsSprites.SEPARATOR)) {
            graphics.blitSprite(FriendsSprites.SEPARATOR, contentLeft, sepY, overlayWidth, SEPARATOR_HEIGHT);
        } else {
            graphics.fill(contentLeft, sepY, contentLeft + overlayWidth, sepY + 1, 0xFF1A1A1A);
            graphics.fill(contentLeft, sepY + 1, contentLeft + overlayWidth, sepY + 2, 0xFF444444);
        }
    }
}
