package net.sculknet.sculklink.ui;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.CommonLayouts;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.HttpUtil;
import net.minecraft.world.level.GameType;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.api.HostGameMode;
import net.sculknet.sculklink.api.HostOptions;
import net.sculknet.sculklink.api.HostStatus;
import net.sculknet.sculklink.api.SculkLinkApi;
import net.sculknet.sculklink.api.SculkLinkException;

import java.util.Arrays;
import java.util.concurrent.CompletionException;

public final class HostWorldScreen extends Screen {
    private static final int PORT_LOWER_BOUND = 1024;
    private static final int PORT_HIGHER_BOUND = 65535;
    private static final Component TITLE = Component.translatable("menu.multiplayerOptions.title");
    private static final Component NETWORK_HEADER = Component.translatable("menu.multiplayerOptions.network.header")
        .withStyle(ChatFormatting.UNDERLINE, ChatFormatting.BOLD);
    private static final Component OTHER_PLAYERS_HEADER = Component.translatable("menu.multiplayerOptions.otherPlayers.header")
        .withStyle(ChatFormatting.UNDERLINE, ChatFormatting.BOLD);
    private static final Component NETWORK_LABEL = Component.translatable("menu.multiplayerOptions.network");
    private static final Component ALLOW_COMMANDS_LABEL = Component.translatable("selectWorld.allowCommands");
    private static final Component GAME_MODE_LABEL = Component.translatable("selectWorld.gameMode");
    private static final Component PORT_INFO_TEXT = Component.translatable("lanServer.port");
    private static final Component PORT_UNAVAILABLE = Component.translatable("lanServer.port.unavailable", PORT_LOWER_BOUND, PORT_HIGHER_BOUND);
    private static final Component INVALID_PORT = Component.translatable("lanServer.port.invalid", PORT_LOWER_BOUND, PORT_HIGHER_BOUND);
    private static final Component APPLY_CHANGES = Component.translatable("menu.multiplayerOptions.applyChanges");
    private static final ResourceLocation INWORLD_LIST_BG = ResourceLocation.withDefaultNamespace("textures/gui/inworld_menu_list_background.png");

    private enum MultiplayerScope {
        OFF("menu.multiplayerOptions.network.off", "menu.multiplayerOptions.network.off.tooltip"),
        LAN("menu.multiplayerOptions.network.lan", "menu.multiplayerOptions.network.lan.tooltip"),
        ONLINE("menu.multiplayerOptions.network.online", "menu.multiplayerOptions.network.online.tooltip");
        private final String nameKey;
        private final String tooltipKey;
        MultiplayerScope(String nameKey, String tooltipKey) { this.nameKey = nameKey; this.tooltipKey = tooltipKey; }
        String nameKey() { return nameKey; }
        String tooltipKey() { return tooltipKey; }
    }

    private static MultiplayerScope currentScope(IntegratedServer server) {
        HostStatus status = SculkLinkApi.get().hostStatus();
        if (status.onlineState() != HostStatus.OnlineState.OFFLINE) return MultiplayerScope.ONLINE;
        return server.isPublished() ? MultiplayerScope.LAN : MultiplayerScope.OFF;
    }

    private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this);
    private final Screen parent;

    private MultiplayerScope initialScope = MultiplayerScope.OFF;
    private MultiplayerScope wantedScope = MultiplayerScope.OFF;
    private GameType initialGameMode = GameType.SURVIVAL;
    private GameType gameMode = GameType.SURVIVAL;
    private boolean initialCommands;
    private boolean commands;
    private int port = HttpUtil.getAvailablePort();
    private boolean portValid = true;
    private Button applyChanges;
    private EditBox portEdit;

    public HostWorldScreen(Screen parent) {
        super(TITLE);
        this.parent = parent;
    }

    @Override
    protected void init() {
        IntegratedServer server = this.minecraft != null ? this.minecraft.getSingleplayerServer() : null;
        if (server == null) {
            onClose();
            return;
        }

        this.initialScope = currentScope(server);
        this.wantedScope = this.initialScope;
        if (server.isPublished() && server.getPort() > 0) {
            this.port = server.getPort();
        }

        this.layout.addTitleHeader(this.title, this.font);
        LinearLayout content = this.layout.addToContents(LinearLayout.vertical().spacing(8));
        content.defaultCellSetting().alignHorizontallyCenter();

        content.addChild(new StringWidget(NETWORK_HEADER, this.font));

        MultiplayerScope[] scopes = SculkLink.getFriendsManager().needsOptIn()
            ? Arrays.stream(MultiplayerScope.values()).filter(s -> s != MultiplayerScope.ONLINE).toArray(MultiplayerScope[]::new)
            : MultiplayerScope.values();

        content.addChild(
            CycleButton.<MultiplayerScope>builder(scope -> Component.translatable(scope.nameKey()))
                .withValues(scopes)
                .withInitialValue(this.initialScope)
                .withTooltip(scope -> Tooltip.create(Component.translatable(scope.tooltipKey())))
                .create(0, 0, 150, 20, NETWORK_LABEL, (btn, value) -> {
                    this.wantedScope = value;
                    updateApplyChangesState();
                })
        );

        this.portEdit = new EditBox(this.font, 0, 0, 150, 20, PORT_INFO_TEXT);
        this.portEdit.setHint(Component.literal(String.valueOf(this.port)));
        this.portEdit.setResponder(value -> {
            Component err = tryParsePort(value);
            this.portEdit.setHint(Component.literal(String.valueOf(this.port)));
            if (err == null) {
                this.portValid = true;
                this.portEdit.setTextColor(-2039584);
                this.portEdit.setTooltip(null);
            } else {
                this.portValid = false;
                this.portEdit.setTextColor(-2142128);
                this.portEdit.setTooltip(Tooltip.create(err));
            }
            updateApplyChangesState();
        });
        content.addChild(CommonLayouts.labeledElement(this.font, this.portEdit, PORT_INFO_TEXT));

        content.addChild(new StringWidget(OTHER_PLAYERS_HEADER, this.font));

        LinearLayout otherPlayers = content.addChild(LinearLayout.horizontal().spacing(8));
        otherPlayers.defaultCellSetting().alignHorizontallyCenter();

        GameType forcedGameMode = server.getForcedGameType();
        this.gameMode = forcedGameMode != null ? forcedGameMode : server.getDefaultGameType();
        this.initialGameMode = this.gameMode;
        otherPlayers.addChild(
            CycleButton.builder(GameType::getShortDisplayName)
                .withValues(GameType.SURVIVAL, GameType.SPECTATOR, GameType.CREATIVE, GameType.ADVENTURE)
                .withInitialValue(this.gameMode)
                .create(0, 0, 150, 20, GAME_MODE_LABEL, (btn, value) -> {
                    this.gameMode = value;
                    updateApplyChangesState();
                })
        );

        this.commands = server.isPublished()
            ? server.getPlayerList().isAllowCommandsForAllPlayers()
            : server.getWorldData().isAllowCommands();
        this.initialCommands = this.commands;
        otherPlayers.addChild(
            CycleButton.onOffBuilder(this.commands)
                .create(0, 0, 150, 20, ALLOW_COMMANDS_LABEL, (btn, value) -> {
                    this.commands = value;
                    updateApplyChangesState();
                })
        );

        this.applyChanges = Button.builder(APPLY_CHANGES, b -> applyChanges(server))
            .width(150)
            .build();
        this.applyChanges.active = false;

        LinearLayout footer = this.layout.addToFooter(LinearLayout.horizontal().spacing(8));
        footer.addChild(this.applyChanges);
        footer.addChild(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose()).width(150).build());

        this.layout.visitWidgets(this::addRenderableWidget);
        this.layout.arrangeElements();
    }

    private void applyChanges(IntegratedServer server) {
        if (this.minecraft == null) {
            return;
        }
        this.minecraft.setScreen(null);
        SculkLinkApi api = SculkLinkApi.get();

        if (this.gameMode != this.initialGameMode) {
            server.setDefaultGameType(this.gameMode);
        }
        if (this.commands != this.initialCommands) {
            server.getPlayerList().setAllowCommandsForAllPlayers(this.commands);
        }
        if (this.wantedScope != this.initialScope) {
            switch (this.wantedScope) {
                case OFF -> {
                    api.stopOnlineHosting();
                    sendChatMessage(Component.translatable(SculkLink.getHostSession().isOpenToLan(server)
                        ? "sculklink.hosting.stopped_lan_open"
                        : "menu.multiplayerOptions.publish.stopped"));
                }
                case LAN -> {
                    // Do this before online hosting stops. On failure, online hosting stays as it is.
                    if (!SculkLink.getHostSession().keepOpenForLan(server)) {
                        sendChatMessage(Component.translatable("commands.publish.failed"));
                        break;
                    }
                    api.stopOnlineHosting();
                    int lanPort = this.port > 0 ? this.port : HttpUtil.getAvailablePort();
                    boolean ok = server.isPublished() || server.publishServer(this.gameMode, this.commands, lanPort);
                    sendChatMessage(ok
                        ? Component.translatable(
                            "menu.multiplayerOptions.publish.started.lan",
                            ComponentUtils.copyOnClickText(String.valueOf(server.getPort()))
                        )
                        : Component.translatable("commands.publish.failed"));
                }
                case ONLINE -> {
                    HostOptions options = HostOptions.defaults()
                        .withGameMode(toHostGameMode(this.gameMode))
                        .withAllowCommands(this.commands)
                        .withPort(this.port >= PORT_LOWER_BOUND && this.port <= PORT_HIGHER_BOUND ? this.port : 0);
                    api.startHosting(options, SculkLink.getFriendsAccessPolicy()).whenComplete((status, err) -> {
                        if (err != null) {
                            SculkLink.LOGGER.warn("Could not start SculkLink hosting: {}", err.getMessage());
                            sendChatMessage(Component.translatable("commands.publish.failed"));
                            Throwable cause = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
                            if (cause instanceof SculkLinkException) {
                                sendChatMessage(Component.literal(cause.getMessage()));
                            }
                            return;
                        }
                        sendChatMessage(Component.translatable("menu.multiplayerOptions.publish.started.online"));
                    });
                }
            }
        }
    }

    private void sendChatMessage(Component message) {
        if (this.minecraft != null) {
            if (this.minecraft.gui != null) {
                this.minecraft.gui.getChat().addMessage(message);
            }
            this.minecraft.getNarrator().sayNow(message);
            this.minecraft.updateTitle();
        }
    }

    private static HostGameMode toHostGameMode(GameType gameType) {
        return switch (gameType) {
            case SURVIVAL -> HostGameMode.SURVIVAL;
            case CREATIVE -> HostGameMode.CREATIVE;
            case ADVENTURE -> HostGameMode.ADVENTURE;
            case SPECTATOR -> HostGameMode.SPECTATOR;
        };
    }

    private void updateApplyChangesState() {
        if (this.applyChanges != null) {
            boolean changed = this.wantedScope != this.initialScope
                || this.gameMode != this.initialGameMode
                || this.commands != this.initialCommands;
            this.applyChanges.active = this.portValid && changed;
        }
    }

    private Component tryParsePort(String value) {
        if (value == null || value.isBlank()) {
            this.port = HttpUtil.getAvailablePort();
            return null;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            if (parsed < PORT_LOWER_BOUND || parsed > PORT_HIGHER_BOUND) {
                return INVALID_PORT;
            }
            if (!HttpUtil.isPortAvailable(parsed)) {
                return PORT_UNAVAILABLE;
            }
            this.port = parsed;
            return null;
        } catch (NumberFormatException e) {
            this.port = HttpUtil.getAvailablePort();
            return INVALID_PORT;
        }
    }

    @Override
    protected void repositionElements() {
        this.layout.arrangeElements();
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.renderBackground(graphics, mouseX, mouseY, partialTick);
        int headerH = this.layout.getHeaderHeight();
        int footerH = this.layout.getFooterHeight();
        int contentH = this.layout.getContentHeight();
        ResourceLocation headerSeparator = this.minecraft != null && this.minecraft.level == null
            ? Screen.HEADER_SEPARATOR
            : Screen.INWORLD_HEADER_SEPARATOR;
        ResourceLocation footerSeparator = this.minecraft != null && this.minecraft.level == null
            ? Screen.FOOTER_SEPARATOR
            : Screen.INWORLD_FOOTER_SEPARATOR;
        RenderSystem.enableBlend();
        graphics.blit(headerSeparator, 0, headerH - 2, 0.0F, 0.0F, this.width, 2, 32, 2);
        graphics.blit(footerSeparator, 0, this.height - footerH - 2, 0.0F, 0.0F, this.width, 2, 32, 2);
        graphics.blit(INWORLD_LIST_BG, 0, headerH, (float) this.width, (float) (this.height - footerH), this.width, Math.max(0, contentH - 2), 32, 32);
        RenderSystem.disableBlend();
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) {
            this.minecraft.setScreen(parent);
        }
    }
}
