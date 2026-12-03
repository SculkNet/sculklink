package net.sculknet.sculklink.mixin;

import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.sculknet.sculklink.ui.FriendsIconButton;
import net.sculknet.sculklink.ui.FriendsScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TitleScreen.class)
public abstract class TitleScreenMixin extends Screen {
    private static final int ROW_SPACING = 24;
    private static final int ICON_SIZE = 20;
    private static final int ICON_GAP = 4;

    protected TitleScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "init", at = @At("TAIL"))
    private void sculklink$layoutTitleScreen(CallbackInfo ci) {
        int centerX = this.width / 2;

        AbstractWidget optionsButton = null;
        AbstractWidget quitButton = null;
        AbstractWidget languageButton = null;
        AbstractWidget accessibilityButton = null;
        int lowestMainButtonY = -1;

        for (GuiEventListener child : this.children()) {
            if (!(child instanceof AbstractWidget widget)) {
                continue;
            }
            String key = translationKey(widget.getMessage());
            if ("menu.options".equals(key)) {
                optionsButton = widget;
            } else if ("menu.quit".equals(key)) {
                quitButton = widget;
            } else if ("options.language".equals(key)) {
                languageButton = widget;
            } else if ("options.accessibility".equals(key)) {
                accessibilityButton = widget;
            } else if (widget.getWidth() >= 190 && widget.getY() < this.height - 40) {
                lowestMainButtonY = Math.max(lowestMainButtonY, widget.getY());
            }
        }

        if (lowestMainButtonY < 0) {
            lowestMainButtonY = this.height / 4 + 48 + ROW_SPACING * 2;
        }

        // Exact 26.3 TitleScreen layout:
        // topPos += 24 -> 3 centered 20x20 icons with 4px gap (total width 68px)
        // topPos += 24 -> Options... and Quit Game
        int iconRowY = lowestMainButtonY + ROW_SPACING;
        int totalIconsWidth = 3 * ICON_SIZE + 2 * ICON_GAP;
        int startX = centerX - totalIconsWidth / 2;

        this.addRenderableWidget(new FriendsIconButton(startX, iconRowY, button -> {
            if (this.minecraft != null) {
                FriendsScreen.openOrConfirm(this.minecraft, this);
            }
        }));

        if (languageButton != null) {
            languageButton.setPosition(startX + ICON_SIZE + ICON_GAP, iconRowY);
        }
        if (accessibilityButton != null) {
            accessibilityButton.setPosition(startX + (ICON_SIZE + ICON_GAP) * 2, iconRowY);
        }

        int bottomRowY = iconRowY + ROW_SPACING;
        if (optionsButton != null) {
            optionsButton.setY(bottomRowY);
        }
        if (quitButton != null) {
            quitButton.setY(bottomRowY);
        }
    }

    private static String translationKey(Component component) {
        if (component != null && component.getContents() instanceof TranslatableContents translatable) {
            return translatable.getKey();
        }
        return null;
    }
}
