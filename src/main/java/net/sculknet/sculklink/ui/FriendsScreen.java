package net.sculknet.sculklink.ui;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.yggdrasil.ProfileResult;
import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.client.gui.components.PopupScreen;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.client.resources.PlayerSkin;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.mojang.FriendModels.ActionResult;
import net.sculknet.sculklink.mojang.FriendModels.FriendData;
import net.sculknet.sculklink.mojang.FriendModels.FriendDto;
import net.sculknet.sculklink.mojang.FriendModels.PresenceStatus;
import net.sculknet.sculklink.mojang.FriendsApiClient;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

public final class FriendsScreen extends Screen {
    // Exact 1:1 constants from Minecraft 26.3 FriendsOverlayScreen / AddFriendWidget / AbstractFriendsTab / FriendEntry
    private static final int OVERLAY_WIDTH = 220;
    private static final int BG_BORDER_WIDTH = 8;
    private static final int TAB_BUTTON_WIDTH = 110;
    private static final int TAB_BUTTON_HEIGHT = 20;
    private static final int WINDOW_MARGIN = 8;
    private static final int LIST_CONTENT_WIDTH = OVERLAY_WIDTH - WINDOW_MARGIN * 2; // 204
    private static final int INPUT_TOP_PADDING = 3;
    private static final int INPUT_SPACING = 3;
    private static final int ADD_BUTTON_SIZE = 20;
    private static final int EDIT_BOX_WIDTH = OVERLAY_WIDTH - ADD_BUTTON_SIZE - INPUT_SPACING - WINDOW_MARGIN * 2; // 181
    private static final int PROFILE_NAME_MARGIN = 6;
    private static final int PROFILE_NAME_HEIGHT = 9;
    private static final int SEPARATOR_PADDING = 4;
    private static final int SEPARATOR_HEIGHT = 2;
    private static final int ADD_WIDGET_HEIGHT =
        INPUT_TOP_PADDING + ADD_BUTTON_SIZE + PROFILE_NAME_MARGIN + PROFILE_NAME_HEIGHT + SEPARATOR_PADDING + SEPARATOR_HEIGHT; // 44
    private static final int FACE_SIZE = 24;
    private static final int ENTRY_PADDING = 4;
    private static final int ROW_HEIGHT = FACE_SIZE + ENTRY_PADDING; // 28
    private static final int SECTION_HEADER_HEIGHT = 14;
    private static final int FOOTER_HEIGHT = 24;
    private static final int SCROLL_STEP_PX = 14;
    private static final int COLOR_GRAY = 0xFFA0A0A0;
    private static final int COLOR_ONLINE = 0xFF00FF00;
    private static final String SAFETY_URL = "https://aka.ms/MCMultiplayerHelp";

    private static final ResourceLocation SPRITE_SEND = ResourceLocation.withDefaultNamespace("friends/send_request");
    private static final ResourceLocation SPRITE_REMOVE = ResourceLocation.withDefaultNamespace("friends/remove");
    private static final ResourceLocation SPRITE_CANCEL = ResourceLocation.withDefaultNamespace("friends/cancel");
    private static final ResourceLocation SPRITE_ACCEPT = ResourceLocation.withDefaultNamespace("friends/accept");
    private static final ResourceLocation SPRITE_ACCEPT_HL = ResourceLocation.withDefaultNamespace("friends/accept_highlighted");
    private static final ResourceLocation SPRITE_REJECT = ResourceLocation.withDefaultNamespace("friends/reject");
    private static final ResourceLocation SPRITE_REJECT_HL = ResourceLocation.withDefaultNamespace("friends/reject_highlighted");
    private static final ResourceLocation SPRITE_ILLUSTRATION = ResourceLocation.withDefaultNamespace("friends/illustrations_00");
    private static final ResourceLocation SPRITE_BACKGROUND = ResourceLocation.withDefaultNamespace("friends/background");
    private static final ResourceLocation SPRITE_SEPARATOR = ResourceLocation.withDefaultNamespace("friends/list_separator_top");
    private static final ResourceLocation SPRITE_BUTTON = ResourceLocation.withDefaultNamespace("friends/button");
    private static final ResourceLocation SPRITE_BUTTON_HL = ResourceLocation.withDefaultNamespace("friends/button_highlighted");
    private static final ResourceLocation SPRITE_BUTTON_DISABLED = ResourceLocation.withDefaultNamespace("friends/button_disabled");
    private static final ResourceLocation SPRITE_LOADING = ResourceLocation.withDefaultNamespace("friends/loading");
    private static final ResourceLocation SPRITE_SCROLLER = ResourceLocation.withDefaultNamespace("widget/scroller");
    private static final ResourceLocation SPRITE_SCROLLER_BG = ResourceLocation.withDefaultNamespace("widget/scroller_background");

    private static final Map<UUID, Supplier<PlayerSkin>> SKIN_CACHE = new ConcurrentHashMap<>();

    private final Screen parent;
    private final Runnable changeListener;

    private boolean showRequestsTab;
    private int scrollPx;
    private boolean draggingScrollbar;
    private boolean actionInFlight;
    private EditBox addFriendInput;
    private SpriteFallbackButton sendRequestButton;
    private Component statusBanner = Component.empty();
    private int statusColor = 0xAAAAAA;

    private int contentLeft;
    private int contentTop;
    private int contentHeight;
    private int bgLeft;
    private int bgTop;
    private int bgWidth;
    private int bgHeight;
    private int tabLeft;
    private int tabTop;

    private int safetyLinkLeft;
    private int safetyLinkTop;
    private int safetyLinkRight;
    private int safetyLinkBottom;
    private int profileNameLeft;
    private int profileNameTop;
    private int profileNameRight;
    private int profileNameBottom;

    private final List<Button> rowButtons = new ArrayList<>();

    public static void openOrConfirm(Minecraft mc, Screen parent) {
        if (mc == null) {
            return;
        }
        if (SculkLink.getFriendsManager().needsOptIn()) {
            mc.setScreen(new FriendsListConfirmScreen(parent, () -> mc.setScreen(new FriendsScreen(parent))));
        } else {
            mc.setScreen(new FriendsScreen(parent));
        }
    }

    public FriendsScreen(Screen parent) {
        super(Component.translatable("sculklink.ui.friends.title"));
        this.parent = parent;
        this.changeListener = () -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen == this) {
                mc.execute(this::rebuildRowButtons);
            }
        };
    }

    @Override
    protected void init() {
        SculkLink.getFriendsManager().addChangeListener(changeListener);
        SculkLink.getFriendsManager().refreshAsync();
        SculkLink.getSignalingClient().acquireRelay("friends-ui")
            .thenRun(() -> SculkLink.getFriendsManager().queryOnlineFriendsForHosting());

        this.contentLeft = (this.width - OVERLAY_WIDTH) / 2;
        this.contentHeight = Math.max(120, this.height - 80);
        this.contentTop = (this.height - this.contentHeight) / 2;
        this.bgLeft = this.contentLeft - BG_BORDER_WIDTH;
        this.bgTop = this.contentTop - BG_BORDER_WIDTH;
        this.bgWidth = OVERLAY_WIDTH + BG_BORDER_WIDTH * 2;
        this.bgHeight = this.contentHeight + BG_BORDER_WIDTH * 2 + 1;
        this.tabLeft = this.contentLeft;
        this.tabTop = this.contentTop - TAB_BUTTON_HEIGHT - 7;

        if (!showRequestsTab) {
            int inputX = contentLeft + WINDOW_MARGIN;
            int inputY = contentTop + INPUT_TOP_PADDING;
            addFriendInput = new EditBox(this.font, inputX, inputY, EDIT_BOX_WIDTH, ADD_BUTTON_SIZE, Component.translatable("sculklink.ui.friends.add_placeholder"));
            addFriendInput.setHint(Component.translatable("sculklink.ui.friends.add_placeholder"));
            addFriendInput.setMaxLength(16);
            addFriendInput.setResponder(this::updateSendButtonState);
            addRenderableWidget(addFriendInput);

            sendRequestButton = new SpriteFallbackButton(
                inputX + EDIT_BOX_WIDTH + INPUT_SPACING, inputY, ADD_BUTTON_SIZE, ADD_BUTTON_SIZE,
                SPRITE_SEND, null, 15, 15,
                Component.literal(">"),
                Component.literal("Enter a valid profile name before sending a friend request"),
                b -> onAddFriend()
            );
            addRenderableWidget(sendRequestButton);
            updateSendButtonState(addFriendInput.getValue());
        } else {
            addFriendInput = null;
            sendRequestButton = null;
        }

        rebuildRowButtons();
    }

    private void updateSendButtonState(String value) {
        if (sendRequestButton == null) {
            return;
        }
        boolean nonBlank = value != null && !value.trim().isEmpty();
        boolean listReady = !SculkLink.getFriendsManager().isInitialLoading() && !actionInFlight;
        sendRequestButton.active = nonBlank && listReady;
        sendRequestButton.loading = actionInFlight;
        sendRequestButton.setTooltip(Tooltip.create(Component.literal(
            nonBlank ? "Send friend request" : "Enter a valid profile name before sending a friend request"
        )));
    }

    private Component getInvalidInputReason(String name) {
        if (this.minecraft != null && this.minecraft.getUser() != null
            && this.minecraft.getUser().getName().equalsIgnoreCase(name)) {
            return Component.literal("You cannot send a friend request to yourself");
        }
        FriendData data = SculkLink.getFriendsManager().getFriendData();
        for (FriendDto f : data.friends()) {
            if (name.equalsIgnoreCase(f.name())) {
                return Component.literal(f.name() + " is already on your Friends List");
            }
        }
        for (FriendDto f : data.outgoingRequests()) {
            if (name.equalsIgnoreCase(f.name())) {
                return Component.literal("You've already sent a friend request to " + f.name());
            }
        }
        for (FriendDto f : data.incomingRequests()) {
            if (name.equalsIgnoreCase(f.name())) {
                return Component.literal(f.name() + " has already sent you a friend request");
            }
        }
        return null;
    }

    private List<FriendDto> sortedFriends(FriendData data) {
        List<FriendDto> list = new ArrayList<>(data.friends());
        list.sort(Comparator
            .comparingInt((FriendDto f) -> presenceSortOrder(SculkLink.getFriendsManager().getPresence(f.profileId())))
            .thenComparing(f -> f.name().toLowerCase()));
        return list;
    }

    private static int presenceSortOrder(PresenceStatus status) {
        return switch (status) {
            case PLAYING_HOSTED_SERVER -> 0;
            case PLAYING_SERVER -> 1;
            case PLAYING_REALMS -> 2;
            case PLAYING_OFFLINE -> 3;
            case ONLINE -> 4;
            case OFFLINE -> 5;
        };
    }

    private int getTotalContentHeight() {
        FriendData data = SculkLink.getFriendsManager().getFriendData();
        if (!showRequestsTab) {
            if (data.friends().isEmpty()) {
                return 0;
            }
            return data.friends().size() * ROW_HEIGHT + FOOTER_HEIGHT;
        }
        int total = 0;
        for (RequestRow row : buildRequestRows(data)) {
            total += row.header() != null ? SECTION_HEADER_HEIGHT : ROW_HEIGHT;
        }
        return total;
    }

    private int getMaxScrollPx() {
        int viewport = Math.max(1, getListBottom() - getListTop());
        return Math.max(0, getTotalContentHeight() - viewport);
    }

    private void clampScroll() {
        scrollPx = Math.max(0, Math.min(scrollPx, getMaxScrollPx()));
    }

    private void rebuildRowButtons() {
        rowButtons.clear();
        clampScroll();

        int listTop = getListTop();
        int listBottom = getListBottom();
        int entryLeft = contentLeft + WINDOW_MARGIN;
        int entryRight = entryLeft + LIST_CONTENT_WIDTH;

        FriendData data = SculkLink.getFriendsManager().getFriendData();
        if (!showRequestsTab) {
            List<FriendDto> friends = sortedFriends(data);
            for (int i = 0; i < friends.size(); i++) {
                int y = listTop + i * ROW_HEIGHT - scrollPx;
                if (y + ROW_HEIGHT <= listTop || y >= listBottom) {
                    continue;
                }
                FriendDto friend = friends.get(i);
                PresenceStatus status = SculkLink.getFriendsManager().getPresence(friend.profileId());
                int btnY = y + (ROW_HEIGHT - 20) / 2;

                if (status.isJoinable()) {
                    rowButtons.add(Button.builder(Component.translatable("sculklink.ui.friends.join"), b -> onJoinFriend(friend))
                        .bounds(entryRight - 20 - 4 - 36, btnY, 36, 20)
                        .build());
                }

                rowButtons.add(new SpriteFallbackButton(
                    entryRight - 20, btnY, 20, 20,
                    SPRITE_REMOVE, null, 13, 11,
                    Component.literal("-").withStyle(ChatFormatting.WHITE),
                    Component.literal("Remove Friend"),
                    b -> confirmRemoveFriend(friend)
                ));
            }
        } else {
            List<RequestRow> rows = buildRequestRows(data);
            int curY = listTop - scrollPx;
            for (RequestRow row : rows) {
                int rowH = row.header() != null ? SECTION_HEADER_HEIGHT : ROW_HEIGHT;
                if (row.header() == null && curY + rowH > listTop && curY < listBottom) {
                    int btnY = curY + (ROW_HEIGHT - 20) / 2;
                    if (row.incoming()) {
                        rowButtons.add(new SpriteFallbackButton(
                            entryRight - 44, btnY, 20, 20,
                            SPRITE_ACCEPT, SPRITE_ACCEPT_HL, 18, 18,
                            Component.literal("✓").withStyle(ChatFormatting.GREEN),
                            Component.literal("Accept"),
                            b -> onAcceptRequest(row.dto())
                        ));
                        rowButtons.add(new SpriteFallbackButton(
                            entryRight - 20, btnY, 20, 20,
                            SPRITE_REJECT, SPRITE_REJECT_HL, 18, 18,
                            Component.literal("x").withStyle(ChatFormatting.RED),
                            Component.literal("Decline"),
                            b -> onRemoveFriend(row.dto(), false)
                        ));
                    } else {
                        rowButtons.add(new SpriteFallbackButton(
                            entryRight - 20, btnY, 20, 20,
                            SPRITE_CANCEL, null, 12, 12,
                            Component.literal("x").withStyle(ChatFormatting.RED),
                            Component.literal("Cancel request"),
                            b -> onRemoveFriend(row.dto(), false)
                        ));
                    }
                }
                curY += rowH;
            }
        }
    }

    private int getListTop() {
        return showRequestsTab ? contentTop : contentTop + ADD_WIDGET_HEIGHT;
    }

    private int getListBottom() {
        return contentTop + contentHeight - (hasFooterStatus() ? 12 : 0);
    }

    private boolean hasFooterStatus() {
        boolean validSession = this.minecraft != null && FriendsApiClient.isValidToken(this.minecraft.getUser().getAccessToken());
        return !validSession || !statusBanner.getString().isEmpty();
    }

    private void confirmRemoveFriend(FriendDto friend) {
        if (this.minecraft == null) {
            return;
        }
        this.minecraft.setScreen(new PopupScreen.Builder(this, Component.literal("Confirm"))
            .setMessage(Component.literal("Are you sure you want to remove this player from your Friends List?"))
            .addButton(Component.literal("Remove"), popup -> {
                this.minecraft.setScreen(this);
                onRemoveFriend(friend, true);
            })
            .addButton(CommonComponents.GUI_CANCEL, popup -> this.minecraft.setScreen(this))
            .build());
    }

    private void onAddFriend() {
        if (addFriendInput == null || sendRequestButton == null || !sendRequestButton.active || actionInFlight) {
            return;
        }
        String name = addFriendInput.getValue().trim();
        if (name.isEmpty()) {
            return;
        }
        Component invalidReason = getInvalidInputReason(name);
        if (invalidReason != null) {
            SculkFriendToast.show(null, name, invalidReason);
            return;
        }
        actionInFlight = true;
        updateSendButtonState(name);
        SculkLink.getFriendsManager().sendFriendRequestAsync(name).thenAccept(result ->
            Minecraft.getInstance().execute(() -> {
                actionInFlight = false;
                switch (result) {
                    case SUCCESS -> {
                        if (addFriendInput != null) {
                            addFriendInput.setValue("");
                        }
                        setStatus(Component.empty(), 0xAAAAAA);
                        SculkFriendToast.showRequestSent(name);
                        rebuildWidgets();
                    }
                    case UNKNOWN_PROFILE -> {
                        SculkFriendToast.show(null, name, Component.literal("There is no player with this profile name"));
                        updateSendButtonState(addFriendInput != null ? addFriendInput.getValue() : "");
                    }
                    case CANNOT_ADD_SELF -> {
                        SculkFriendToast.show(null, name, Component.literal("You cannot send a friend request to yourself"));
                        updateSendButtonState(addFriendInput != null ? addFriendInput.getValue() : "");
                    }
                    case RATE_LIMITED -> {
                        SculkFriendToast.show(null, name, Component.literal("Rate limited. Try again shortly."));
                        updateSendButtonState(addFriendInput != null ? addFriendInput.getValue() : "");
                    }
                    case UNAUTHORIZED -> {
                        setStatus(Component.translatable("sculklink.ui.friends.offline_account"), 0xFF5555);
                        updateSendButtonState(addFriendInput != null ? addFriendInput.getValue() : "");
                    }
                    default -> {
                        SculkFriendToast.show(null, name, Component.literal("Failed to send friend request."));
                        updateSendButtonState(addFriendInput != null ? addFriendInput.getValue() : "");
                    }
                }
            })
        );
    }

    private void onAcceptRequest(FriendDto friend) {
        if (actionInFlight) {
            return;
        }
        actionInFlight = true;
        setRowButtonsEnabled(false);
        SculkLink.getFriendsManager().acceptFriendRequestAsync(friend.profileId()).thenAccept(result ->
            Minecraft.getInstance().execute(() -> {
                actionInFlight = false;
                if (result == ActionResult.SUCCESS) {
                    setStatus(Component.empty(), 0xAAAAAA);
                    SculkFriendToast.showRequestAccepted(friend.profileId(), friend.name());
                    rebuildWidgets();
                } else {
                    setStatus(Component.literal("Failed to accept request."), 0xFF5555);
                    setRowButtonsEnabled(true);
                }
            })
        );
    }

    private void onRemoveFriend(FriendDto friend, boolean showRemovedToast) {
        if (actionInFlight) {
            return;
        }
        actionInFlight = true;
        setRowButtonsEnabled(false);
        SculkLink.getFriendsManager().removeOrDeclineFriendAsync(friend.profileId()).thenAccept(result ->
            Minecraft.getInstance().execute(() -> {
                actionInFlight = false;
                if (result == ActionResult.SUCCESS) {
                    setStatus(Component.empty(), 0xAAAAAA);
                    if (showRemovedToast) {
                        SculkFriendToast.showFriendRemoved(friend.profileId(), friend.name());
                    }
                    rebuildWidgets();
                } else {
                    setStatus(Component.literal("Failed to update friend."), 0xFF5555);
                    setRowButtonsEnabled(true);
                }
            })
        );
    }

    private void setRowButtonsEnabled(boolean enabled) {
        for (Button b : rowButtons) {
            b.active = enabled;
        }
    }

    private void onJoinFriend(FriendDto friend) {
        setStatus(Component.literal("Connecting to " + friend.name() + "..."), 0x55FFFF);
        SculkLink.getClientConnector().joinFriend(friend.profileId(), friend.name(), this)
            .whenComplete((msg, err) -> Minecraft.getInstance().execute(() -> {
                if (err != null) {
                    setStatus(Component.literal("Join failed: " + err.getMessage()), 0xFF5555);
                } else {
                    setStatus(Component.literal(msg), 0x55FF55);
                }
            }));
    }

    private void playClickSound() {
        if (this.minecraft != null) {
            this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
        }
    }

    private void setStatus(Component message, int color) {
        this.statusBanner = message;
        this.statusColor = color;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0) {
            if (mouseY >= tabTop && mouseY <= tabTop + TAB_BUTTON_HEIGHT) {
                if (mouseX >= tabLeft && mouseX < tabLeft + TAB_BUTTON_WIDTH) {
                    if (showRequestsTab) {
                        playClickSound();
                        showRequestsTab = false;
                        scrollPx = 0;
                        rebuildWidgets();
                    }
                    return true;
                }
                if (mouseX >= tabLeft + TAB_BUTTON_WIDTH && mouseX <= tabLeft + TAB_BUTTON_WIDTH * 2) {
                    if (!showRequestsTab) {
                        playClickSound();
                        showRequestsTab = true;
                        scrollPx = 0;
                        rebuildWidgets();
                    }
                    return true;
                }
            }

            if (!showRequestsTab && mouseX >= profileNameLeft && mouseX <= profileNameRight
                && mouseY >= profileNameTop && mouseY <= profileNameBottom && this.minecraft != null && this.minecraft.getUser() != null) {
                playClickSound();
                this.minecraft.keyboardHandler.setClipboard(this.minecraft.getUser().getName());
                return true;
            }

            if (!showRequestsTab && mouseX >= safetyLinkLeft && mouseX <= safetyLinkRight
                && mouseY >= safetyLinkTop && mouseY <= safetyLinkBottom) {
                playClickSound();
                Util.getPlatform().openUri(SAFETY_URL);
                return true;
            }

            int listTop = getListTop();
            int listBottom = getListBottom();
            int barX = contentLeft + WINDOW_MARGIN + LIST_CONTENT_WIDTH + 2;
            if (getMaxScrollPx() > 0 && mouseX >= barX - 1 && mouseX <= barX + 7 && mouseY >= listTop && mouseY <= listBottom) {
                draggingScrollbar = true;
                updateScrollFromMouseY(mouseY);
                return true;
            }

            if (mouseY >= listTop && mouseY <= listBottom) {
                for (Button rowBtn : rowButtons) {
                    if (rowBtn.mouseClicked(mouseX, mouseY, button)) {
                        return true;
                    }
                }
            }

            boolean insideModal = mouseX >= bgLeft && mouseX <= bgLeft + bgWidth
                && mouseY >= bgTop && mouseY <= bgTop + bgHeight;
            boolean insideTabs = mouseX >= tabLeft && mouseX <= tabLeft + TAB_BUTTON_WIDTH * 2
                && mouseY >= tabTop && mouseY <= bgTop;
            if (!insideModal && !insideTabs) {
                onClose();
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (draggingScrollbar && button == 0) {
            updateScrollFromMouseY(mouseY);
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (button == 0 && draggingScrollbar) {
            draggingScrollbar = false;
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    private void updateScrollFromMouseY(double mouseY) {
        int listTop = getListTop();
        int listBottom = getListBottom();
        int trackH = Math.max(1, listBottom - listTop);
        double fraction = Math.max(0.0, Math.min(1.0, (mouseY - listTop) / trackH));
        scrollPx = (int) Math.round(fraction * getMaxScrollPx());
        rebuildRowButtons();
    }

    @Override
    public void resize(Minecraft minecraft, int width, int height) {
        if (parent != null) {
            parent.resize(minecraft, width, height);
        }
        super.resize(minecraft, width, height);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (addFriendInput != null && addFriendInput.isFocused() && (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER)) {
            if (sendRequestButton != null && sendRequestButton.active) {
                playClickSound();
                onAddFriend();
            }
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_O && (addFriendInput == null || !addFriendInput.isFocused())) {
            onClose();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY != 0 && getMaxScrollPx() > 0) {
            scrollPx -= (int) Math.round(scrollY * SCROLL_STEP_PX);
            rebuildRowButtons();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        if (parent != null) {
            parent.render(graphics, -1, -1, partialTick);
            graphics.flush();
        }
        this.renderBlurredBackground(partialTick);
        graphics.fill(0, 0, this.width, this.height, 0x22000000);
        drawModalFrame(graphics);
        drawTabs(graphics, mouseX, mouseY);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);

        int centerX = contentLeft + OVERLAY_WIDTH / 2;
        safetyLinkLeft = safetyLinkRight = safetyLinkTop = safetyLinkBottom = -1;

        if (!showRequestsTab) {
            String myName = this.minecraft != null && this.minecraft.getUser() != null
                ? this.minecraft.getUser().getName()
                : "Player";
            Component prefix = Component.translatable("sculklink.ui.friends.my_profile");
            int prefixX = contentLeft + WINDOW_MARGIN;
            int profileY = contentTop + INPUT_TOP_PADDING + ADD_BUTTON_SIZE + PROFILE_NAME_MARGIN;
            int prefixW = this.font.width(prefix);
            int nameW = this.font.width(myName);

            profileNameLeft = prefixX + prefixW;
            profileNameRight = profileNameLeft + nameW;
            profileNameTop = profileY;
            profileNameBottom = profileY + PROFILE_NAME_HEIGHT;
            boolean hoveringName = mouseX >= profileNameLeft && mouseX <= profileNameRight
                && mouseY >= profileNameTop && mouseY <= profileNameBottom;

            graphics.drawString(this.font, prefix, prefixX, profileY, COLOR_GRAY);
            Component nameComp = hoveringName
                ? Component.literal(myName).withStyle(ChatFormatting.WHITE, ChatFormatting.UNDERLINE)
                : Component.literal(myName).withStyle(ChatFormatting.WHITE);
            graphics.drawString(this.font, nameComp, profileNameLeft, profileY, 0xFFFFFF);
            if (hoveringName) {
                graphics.renderTooltip(this.font, Component.literal("Copy to Clipboard"), mouseX, mouseY);
            }

            // Exact 26.3 separator: x = contentLeft, width = OVERLAY_WIDTH (stays strictly inside the 8px border)
            int sepY = profileY + PROFILE_NAME_HEIGHT + SEPARATOR_PADDING;
            if (hasSprite(SPRITE_SEPARATOR)) {
                graphics.blitSprite(SPRITE_SEPARATOR, contentLeft, sepY, OVERLAY_WIDTH, SEPARATOR_HEIGHT);
            } else {
                graphics.fill(contentLeft, sepY, contentLeft + OVERLAY_WIDTH, sepY + 1, 0xFF1A1A1A);
                graphics.fill(contentLeft, sepY + 1, contentLeft + OVERLAY_WIDTH, sepY + 2, 0xFF444444);
            }
        }

        boolean validSession = this.minecraft != null && FriendsApiClient.isValidToken(this.minecraft.getUser().getAccessToken());
        if (!validSession) {
            graphics.drawCenteredString(this.font, Component.translatable("sculklink.ui.friends.offline_account"), centerX, contentTop + contentHeight - 9, 0xFF5555);
        } else if (!statusBanner.getString().isEmpty()) {
            graphics.drawCenteredString(this.font, statusBanner, centerX, contentTop + contentHeight - 9, statusColor);
        }

        int listTop = getListTop();
        int listBottom = getListBottom();
        int entryLeft = contentLeft + WINDOW_MARGIN;
        boolean highContrast = this.minecraft != null && this.minecraft.options.highContrast().get();
        FriendData data = SculkLink.getFriendsManager().getFriendData();

        graphics.enableScissor(contentLeft, listTop, contentLeft + OVERLAY_WIDTH, listBottom);
        if (validSession && SculkLink.getFriendsManager().isInitialLoading()) {
            int midY = listTop + (listBottom - listTop) / 2 - 10;
            String titleText = showRequestsTab ? "Loading requests..." : "Loading Friends List...";
            String[] dotFrames = {"O o o", "o O o", "o o O", "o O o"};
            String dots = dotFrames[(int) ((Util.getMillis() / 300L) % dotFrames.length)];
            graphics.drawCenteredString(this.font, Component.literal(titleText), centerX, midY, COLOR_GRAY);
            graphics.drawCenteredString(this.font, Component.literal(dots), centerX, midY + 12, COLOR_GRAY);
        } else if (!showRequestsTab) {
            List<FriendDto> friends = sortedFriends(data);
            if (friends.isEmpty()) {
                int viewportH = listBottom - listTop;
                boolean hasIllus = hasSprite(SPRITE_ILLUSTRATION);
                int blockH = (hasIllus ? 48 + 8 : 0) + 46;
                int curY = listTop + Math.max(8, (viewportH - blockH) / 2);
                if (hasIllus) {
                    graphics.blitSprite(SPRITE_ILLUSTRATION, centerX - 64, curY, 128, 48);
                    curY += 56;
                }
                graphics.drawCenteredString(this.font, Component.translatable("sculklink.ui.friends.empty"), centerX, curY, COLOR_GRAY);
                drawSafetyLink(graphics, centerX, curY + 22, mouseX, mouseY);
            } else {
                for (int i = 0; i < friends.size(); i++) {
                    int y = listTop + i * ROW_HEIGHT - scrollPx;
                    if (y + ROW_HEIGHT <= listTop || y >= listBottom) {
                        continue;
                    }
                    if (highContrast) {
                        graphics.fill(entryLeft - 4, y, entryLeft + LIST_CONTENT_WIDTH + 4, y + ROW_HEIGHT, 0xFF000000);
                    }
                    FriendDto friend = friends.get(i);
                    PresenceStatus status = SculkLink.getFriendsManager().getPresence(friend.profileId());
                    int statusTextColor = status == PresenceStatus.OFFLINE ? COLOR_GRAY : COLOR_ONLINE;

                    PlayerSkin skin = resolveSkinStatic(friend.profileId(), friend.name());
                    PlayerFaceRenderer.draw(graphics, skin, entryLeft, y + (ROW_HEIGHT - FACE_SIZE) / 2, FACE_SIZE);

                    int textX = entryLeft + FACE_SIZE + ENTRY_PADDING;
                    int nameY = y + ROW_HEIGHT / 3 - 9 / 2;
                    graphics.drawString(this.font, friend.name(), textX, nameY, 0xFFFFFF);
                    graphics.drawString(this.font, Component.translatable(status.translationKey()), textX, nameY + 11, statusTextColor);
                }
                int footerY = listTop + friends.size() * ROW_HEIGHT - scrollPx + 4;
                if (footerY < listBottom && footerY + FOOTER_HEIGHT > listTop) {
                    drawSafetyLink(graphics, centerX, footerY, mouseX, mouseY);
                }
            }
        } else {
            List<RequestRow> rows = buildRequestRows(data);
            if (rows.isEmpty()) {
                int midY = listTop + (listBottom - listTop) / 2 - 4;
                graphics.drawCenteredString(this.font, Component.translatable("sculklink.ui.friends.requests_empty"), centerX, midY, COLOR_GRAY);
            } else {
                int curY = listTop - scrollPx;
                for (RequestRow row : rows) {
                    int rowH = row.header() != null ? SECTION_HEADER_HEIGHT : ROW_HEIGHT;
                    if (curY + rowH > listTop && curY < listBottom) {
                        if (row.header() != null) {
                            Component header = row.header().copy().withStyle(ChatFormatting.BOLD, ChatFormatting.UNDERLINE);
                            graphics.drawCenteredString(this.font, header, centerX, curY + 2, 0xFFFFFF);
                        } else {
                            if (highContrast) {
                                graphics.fill(entryLeft - 4, curY, entryLeft + LIST_CONTENT_WIDTH + 4, curY + ROW_HEIGHT, 0xFF000000);
                            }
                            PlayerSkin skin = resolveSkinStatic(row.dto().profileId(), row.dto().name());
                            PlayerFaceRenderer.draw(graphics, skin, entryLeft, curY + (ROW_HEIGHT - FACE_SIZE) / 2, FACE_SIZE);
                            int nameY = curY + ROW_HEIGHT / 2 - 9 / 2;
                            graphics.drawString(this.font, row.dto().name(), entryLeft + FACE_SIZE + ENTRY_PADDING, nameY, 0xFFFFFF);
                        }
                    }
                    curY += rowH;
                }
            }
        }

        int clippedMouseX = (mouseY >= listTop && mouseY <= listBottom) ? mouseX : -1;
        int clippedMouseY = (mouseY >= listTop && mouseY <= listBottom) ? mouseY : -1;
        for (Button rowBtn : rowButtons) {
            rowBtn.render(graphics, clippedMouseX, clippedMouseY, partialTick);
        }
        graphics.disableScissor();

        drawScrollbar(graphics, listTop, listBottom);
    }

    private void drawSafetyLink(GuiGraphics graphics, int centerX, int startY, int mouseX, int mouseY) {
        Component safetyPrefix = Component.translatable("sculklink.ui.friends.safety_prefix");
        Component safetyLink = Component.translatable("sculklink.ui.friends.safety_link").withStyle(ChatFormatting.UNDERLINE);
        graphics.drawCenteredString(this.font, safetyPrefix, centerX, startY, COLOR_GRAY);
        int line2Y = startY + 11;
        int linkW = this.font.width(safetyLink);
        safetyLinkLeft = centerX - linkW / 2;
        safetyLinkRight = centerX + linkW / 2;
        safetyLinkTop = line2Y;
        safetyLinkBottom = line2Y + 10;
        boolean hovered = mouseX >= safetyLinkLeft && mouseX <= safetyLinkRight && mouseY >= safetyLinkTop && mouseY <= safetyLinkBottom;
        graphics.drawCenteredString(this.font, safetyLink, centerX, line2Y, hovered ? 0xFFFFFF : COLOR_GRAY);
    }

    private void drawScrollbar(GuiGraphics graphics, int listTop, int listBottom) {
        int maxScroll = getMaxScrollPx();
        if (maxScroll <= 0) {
            return;
        }
        int barX = contentLeft + WINDOW_MARGIN + LIST_CONTENT_WIDTH + 2;
        int barW = 6;
        int trackH = Math.max(10, listBottom - listTop);
        int totalH = getTotalContentHeight();
        int thumbH = Math.max(16, (int) ((double) trackH / totalH * trackH));
        int thumbY = listTop + (int) ((double) scrollPx / maxScroll * (trackH - thumbH));

        if (hasSprite(SPRITE_SCROLLER_BG) && hasSprite(SPRITE_SCROLLER)) {
            graphics.blitSprite(SPRITE_SCROLLER_BG, barX, listTop, barW, trackH);
            graphics.blitSprite(SPRITE_SCROLLER, barX, thumbY, barW, thumbH);
        } else {
            graphics.fill(barX, listTop, barX + barW, listBottom, 0xFF000000);
            graphics.fill(barX + 1, thumbY, barX + barW - 1, thumbY + thumbH, 0xFFC0C0C0);
        }
    }

    public static PlayerSkin resolveSkinStatic(UUID uuid, String name) {
        Supplier<PlayerSkin> supplier = SKIN_CACHE.get(uuid);
        if (supplier != null) {
            return supplier.get();
        }
        PlayerSkin fallback = DefaultPlayerSkin.get(uuid);
        Supplier<PlayerSkin> initial = () -> fallback;
        SKIN_CACHE.put(uuid, initial);

        Minecraft mc = Minecraft.getInstance();
        CompletableFuture.runAsync(() -> {
            try {
                ProfileResult fetched = mc.getMinecraftSessionService().fetchProfile(uuid, false);
                GameProfile profile = fetched != null ? fetched.profile() : new GameProfile(uuid, name);
                Supplier<PlayerSkin> loaded = mc.getSkinManager().lookupInsecure(profile);
                SKIN_CACHE.put(uuid, loaded);
            } catch (Exception ignored) {
            }
        }, Util.backgroundExecutor());
        return fallback;
    }

    private void drawTabs(GuiGraphics graphics, int mouseX, int mouseY) {
        FriendData data = SculkLink.getFriendsManager().getFriendData();
        int incomingCount = data.incomingRequests().size();
        Component friendsLabel = Component.translatable("sculklink.ui.friends.tab.friends");
        Component requestsLabel = Component.translatable("sculklink.ui.friends.tab.requests")
            .append(" (" + incomingCount + ")");

        boolean hoverFriends = mouseX >= tabLeft && mouseX < tabLeft + TAB_BUTTON_WIDTH
            && mouseY >= tabTop && mouseY <= tabTop + TAB_BUTTON_HEIGHT;
        boolean hoverRequests = mouseX >= tabLeft + TAB_BUTTON_WIDTH && mouseX <= tabLeft + TAB_BUTTON_WIDTH * 2
            && mouseY >= tabTop && mouseY <= tabTop + TAB_BUTTON_HEIGHT;

        drawSingleTab(graphics, tabLeft, tabTop, TAB_BUTTON_WIDTH, TAB_BUTTON_HEIGHT, friendsLabel, !showRequestsTab, hoverFriends);
        drawSingleTab(graphics, tabLeft + TAB_BUTTON_WIDTH, tabTop, TAB_BUTTON_WIDTH, TAB_BUTTON_HEIGHT, requestsLabel, showRequestsTab, hoverRequests);
    }

    private void drawSingleTab(GuiGraphics graphics, int x, int y, int w, int h, Component label, boolean selected, boolean hovered) {
        if (hasSprite(SPRITE_BUTTON)) {
            ResourceLocation sprite = selected
                ? (hovered && hasSprite(SPRITE_BUTTON_HL) ? SPRITE_BUTTON_HL : SPRITE_BUTTON)
                : (hovered && hasSprite(SPRITE_BUTTON_HL) ? SPRITE_BUTTON_HL : SPRITE_BUTTON_DISABLED);
            graphics.blitSprite(sprite, x, y, w, h);
        } else {
            int bg = selected ? 0xFF6B6B6B : 0xFF2B2B2B;
            graphics.fill(x, y, x + w, y + h, 0xFF000000);
            graphics.fill(x + 1, y + 1, x + w - 1, y + h, bg);
        }
        int textY = y + (h - 8) / 2 + (selected ? 0 : 1);
        graphics.drawCenteredString(this.font, label, x + w / 2, textY, selected ? 0xFFFFFF : 0xCCCCCC);
        if (selected) {
            int underlineW = Math.min(this.font.width(label), w - 4);
            int ux = x + (w - underlineW) / 2;
            graphics.fill(ux, y + h - 2, ux + underlineW, y + h - 1, 0xFFFFFFFF);
        }
    }

    private void drawModalFrame(GuiGraphics graphics) {
        if (hasSprite(SPRITE_BACKGROUND)) {
            graphics.blitSprite(SPRITE_BACKGROUND, bgLeft, bgTop, bgWidth, bgHeight);
            return;
        }

        int x = bgLeft;
        int y = bgTop;
        int w = bgWidth;
        int h = bgHeight;
        graphics.fill(x - 1, y - 1, x + w + 1, y + h + 1, 0xFF000000);
        graphics.fill(x, y, x + w, y + h, 0xFFC6C6C6);
        graphics.fill(x, y, x + w, y + 2, 0xFFFFFFFF);
        graphics.fill(x, y, x + 2, y + h, 0xFFFFFFFF);
        graphics.fill(x, y + h - 2, x + w, y + h, 0xFF555555);
        graphics.fill(x + w - 2, y, x + w, y + h, 0xFF555555);
        graphics.fill(x + 3, y + 3, x + w - 3, y + h - 3, 0xFF141414);
        graphics.fill(x + 4, y + 4, x + w - 4, y + h - 4, 0xFF313131);
    }

    private static boolean hasSprite(ResourceLocation spriteId) {
        ResourceLocation texturePath = ResourceLocation.fromNamespaceAndPath(
            spriteId.getNamespace(),
            "textures/gui/sprites/" + spriteId.getPath() + ".png"
        );
        return Minecraft.getInstance().getResourceManager().getResource(texturePath).isPresent();
    }

    @Override
    public void removed() {
        SculkLink.getFriendsManager().removeChangeListener(changeListener);
        SculkLink.getSignalingClient().releaseRelay("friends-ui");
        super.removed();
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) {
            this.minecraft.setScreen(parent);
        }
    }

    private static List<RequestRow> buildRequestRows(FriendData data) {
        List<RequestRow> rows = new ArrayList<>();
        if (!data.incomingRequests().isEmpty()) {
            rows.add(RequestRow.sectionHeader(Component.translatable("sculklink.ui.friends.incoming")));
            for (FriendDto incoming : data.incomingRequests()) {
                rows.add(new RequestRow(null, incoming, true));
            }
        }
        if (!data.outgoingRequests().isEmpty()) {
            rows.add(RequestRow.sectionHeader(Component.translatable("sculklink.ui.friends.outgoing")));
            for (FriendDto outgoing : data.outgoingRequests()) {
                rows.add(new RequestRow(null, outgoing, false));
            }
        }
        return rows;
    }

    private record RequestRow(Component header, FriendDto dto, boolean incoming) {
        static RequestRow sectionHeader(Component title) {
            return new RequestRow(title, null, false);
        }
    }

    private static final class SpriteFallbackButton extends Button {
        private final ResourceLocation sprite;
        private final ResourceLocation highlightedSprite;
        private final int spriteW;
        private final int spriteH;
        boolean loading;

        SpriteFallbackButton(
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
            if (hasSprite(SPRITE_BUTTON)) {
                ResourceLocation bg = !this.active && hasSprite(SPRITE_BUTTON_DISABLED)
                    ? SPRITE_BUTTON_DISABLED
                    : (this.isHoveredOrFocused() && hasSprite(SPRITE_BUTTON_HL) ? SPRITE_BUTTON_HL : SPRITE_BUTTON);
                graphics.blitSprite(bg, this.getX(), this.getY(), this.getWidth(), this.getHeight());
            } else {
                super.renderWidget(graphics, mouseX, mouseY, partialTick);
            }

            if (loading && hasSprite(SPRITE_LOADING)) {
                int sx = this.getX() + (this.getWidth() - 5) / 2;
                int sy = this.getY() + (this.getHeight() - 6) / 2;
                graphics.blitSprite(SPRITE_LOADING, sx, sy, 5, 6);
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
