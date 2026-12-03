package net.sculknet.sculklink.mixin;

import net.minecraft.SharedConstants;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.SpriteIconButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.social.SocialInteractionsScreen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.CommonLinks;
import net.sculknet.sculklink.ui.FriendsIconButton;
import net.sculknet.sculklink.ui.FriendsScreen;
import net.sculknet.sculklink.ui.HostWorldScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PauseScreen.class)
public abstract class PauseScreenMixin extends Screen {
    private static final ResourceLocation BUG_SPRITE = ResourceLocation.withDefaultNamespace("pause_menu/bug");
    private static final ResourceLocation FEEDBACK_SPRITE = ResourceLocation.withDefaultNamespace("pause_menu/social_interactions");
    private static final ResourceLocation PLAYER_REPORTING_SPRITE = ResourceLocation.withDefaultNamespace("pause_menu/player_reporting");
    private static final Tooltip NO_PLAYERS_TO_REPORT_TOOLTIP = Tooltip.create(Component.literal("There are no players to report"));

    protected PauseScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "createPauseMenu", at = @At("TAIL"))
    private void sculklink$updatePauseMenu(CallbackInfo ci) {
        if (this.minecraft == null) {
            return;
        }

        AbstractWidget feedbackButton = null;
        AbstractWidget serverLinksButton = null;
        AbstractWidget reportBugsButton = null;
        AbstractWidget optionsButton = null;
        AbstractWidget lanButton = null;
        AbstractWidget playerReportingTextButton = null;

        for (GuiEventListener child : this.children()) {
            if (child instanceof AbstractWidget widget
                && widget.getMessage().getContents() instanceof TranslatableContents tc) {
                switch (tc.getKey()) {
                    case "menu.sendFeedback", "menu.feedback" -> feedbackButton = widget;
                    case "menu.serverLinks" -> serverLinksButton = widget;
                    case "menu.reportBugs" -> reportBugsButton = widget;
                    case "menu.options" -> optionsButton = widget;
                    case "menu.shareToLan" -> lanButton = widget;
                    case "menu.playerReporting" -> playerReportingTextButton = widget;
                    default -> {}
                }
            }
        }

        // Replace Give Feedback / Report Bugs row with the 26.2-snapshot-7 / 26.3 centered 4-icon row:
        // [bug] [feedback] [friends] [player_reporting] (20x20 each, 4 px spacing -> 92 px total width).
        int rowY;
        if (feedbackButton != null) {
            rowY = feedbackButton.getY();
            this.removeWidget(feedbackButton);
        } else if (serverLinksButton != null) {
            rowY = serverLinksButton.getY();
        } else if (reportBugsButton != null) {
            rowY = reportBugsButton.getY();
        } else {
            rowY = this.height / 4 + 72 - 16;
        }
        if (reportBugsButton != null) {
            this.removeWidget(reportBugsButton);
        }

        int startX = this.width / 2 - 46;

        SpriteIconButton bugIconButton = SpriteIconButton.builder(
                Component.translatable("menu.reportBugs"),
                ConfirmLinkScreen.confirmLink(this, CommonLinks.SNAPSHOT_BUGS_FEEDBACK),
                true
            )
            .width(20)
            .sprite(BUG_SPRITE, 15, 15)
            .build();
        bugIconButton.setPosition(startX, rowY);
        bugIconButton.setTooltip(Tooltip.create(Component.translatable("menu.reportBugs")));
        this.addRenderableWidget(bugIconButton);

        SpriteIconButton feedbackIconButton = SpriteIconButton.builder(
                Component.translatable("menu.sendFeedback"),
                ConfirmLinkScreen.confirmLink(
                    this,
                    SharedConstants.getCurrentVersion().isStable() ? CommonLinks.RELEASE_FEEDBACK : CommonLinks.SNAPSHOT_FEEDBACK
                ),
                true
            )
            .width(20)
            .sprite(FEEDBACK_SPRITE, 15, 15)
            .build();
        feedbackIconButton.setPosition(startX + 24, rowY);
        feedbackIconButton.setTooltip(Tooltip.create(Component.translatable("menu.sendFeedback")));
        this.addRenderableWidget(feedbackIconButton);

        this.addRenderableWidget(new FriendsIconButton(startX + 48, rowY, button ->
            FriendsScreen.openOrConfirm(this.minecraft, this)
        ));

        SpriteIconButton reportingIconButton = SpriteIconButton.builder(
                Component.translatable("menu.playerReporting"),
                button -> this.minecraft.setScreen(new SocialInteractionsScreen(this)),
                true
            )
            .width(20)
            .sprite(PLAYER_REPORTING_SPRITE, 15, 15)
            .build();
        reportingIconButton.setPosition(startX + 72, rowY);
        reportingIconButton.setTooltip(Tooltip.create(Component.translatable("menu.playerReporting")));

        IntegratedServer integratedServer = this.minecraft.getSingleplayerServer();
        if (integratedServer != null && this.minecraft.player != null) {
            boolean hasOtherPlayers = this.minecraft.player.connection.getOnlinePlayers().stream()
                .anyMatch(info -> !info.getProfile().getId().equals(this.minecraft.player.getUUID()));
            if (!hasOtherPlayers) {
                reportingIconButton.active = false;
                reportingIconButton.setTooltip(NO_PLAYERS_TO_REPORT_TOOLTIP);
            }
        }
        this.addRenderableWidget(reportingIconButton);

        if (this.minecraft.hasSingleplayerServer()) {
            // Replace vanilla "Open to LAN" button with 26.2-snapshot-7 "Multiplayer..." button
            if (lanButton != null) {
                int x = lanButton.getX();
                int y = lanButton.getY();
                int w = lanButton.getWidth();
                int h = lanButton.getHeight();
                this.removeWidget(lanButton);
                this.addRenderableWidget(Button.builder(Component.literal("Multiplayer..."), button ->
                    this.minecraft.setScreen(new HostWorldScreen(this))
                ).bounds(x, y, w, h).build());
            }
        } else if (playerReportingTextButton != null && optionsButton != null) {
            // Remote server: Player Reporting moved into the icon row.
            // If Server Links is present, move it into that right-hand slot; otherwise widen Options... to 204 px.
            int rightX = playerReportingTextButton.getX();
            int rightY = playerReportingTextButton.getY();
            this.removeWidget(playerReportingTextButton);
            if (serverLinksButton != null) {
                serverLinksButton.setPosition(rightX, rightY);
                serverLinksButton.setWidth(98);
            } else {
                optionsButton.setWidth(204);
            }
        }
    }
}
