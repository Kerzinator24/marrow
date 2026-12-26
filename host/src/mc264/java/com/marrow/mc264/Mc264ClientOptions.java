package com.marrow.mc264;

import com.marrow.hostcore.HostQueryCodec;
import com.marrow.hostcore.PlayerOpsCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.player.PlayerModelPart;

/** Reads and sets the options of vanilla's options screens by their {@code options.txt} name. */
final class Mc264ClientOptions {
    /** Kinds and sizes matching {@code packages/sdk/client_option.blood}. */
    static final int KIND_TOGGLE = 0;
    static final int KIND_CHOICE = 1;
    static final int KIND_SLIDER = 2;
    static final int REQ_HDR_BYTES = 16;
    static final int HDR_BYTES = 20;
    static final int NAME_MAX_BYTES = 64;

    private static final String SOUND_PREFIX = "soundCategory_";
    private static final String MODEL_PART_PREFIX = "modelPart_";

    private Mc264ClientOptions() {}

    static long handle(Minecraft mc, byte[] in, byte[] out) {
        if (mc == null || mc.options == null || !isRequest(in) || out == null || out.length < HDR_BYTES) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        String name = new String(in, REQ_HDR_BYTES, in.length - REQ_HDR_BYTES, StandardCharsets.UTF_8);
        boolean set = in[0] == 1;
        double position = Double.longBitsToDouble(Integer.toUnsignedLong(Mc264ServerMenu.le32(in, 8))
            | ((long) Mc264ServerMenu.le32(in, 12) << 32));
        PlayerModelPart part = modelPart(name);
        if (part != null) {
            if (set) {
                if (!accepts(KIND_TOGGLE, 2, position)) {
                    return HostQueryCodec.ERR_NOT_FOUND;
                }
                mc.options.setModelPart(part, position == 1.0);
            }
            boolean on = mc.options.isModelPartEnabled(part);
            return reply(out, KIND_TOGGLE, 2, on ? 1.0 : 0.0,
                CommonComponents.optionStatus(part.getName(), on).getString());
        }
        OptionInstance<?> option = byName(mc.options, name);
        if (option == null || set && !(isSettable(name) && set(mc, option, name, position))) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        return read(mc.options, option, out);
    }

    /** A bounded name after a header of {@code set: u8 (0 or 1)}, seven zero bytes and the position. */
    static boolean isRequest(byte[] in) {
        if (in == null || in.length <= REQ_HDR_BYTES || in.length > REQ_HDR_BYTES + NAME_MAX_BYTES
            || (in[0] & 0xFF) > 1) {
            return false;
        }
        for (int i = 1; i < 8; i++) {
            if (in[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /** {@code hideLightningFlashes} protects photosensitive players, so mods can only read it. */
    static boolean isSettable(String name) {
        return !"hideLightningFlashes".equals(name);
    }

    static boolean accepts(int kind, int count, double position) {
        return kind == KIND_SLIDER
            ? position >= 0.0 && position <= 1.0
            : position >= 0.0 && position < count && position == Math.rint(position);
    }

    private static <T> long read(Options options, OptionInstance<T> option, byte[] out) {
        // The vanilla widget is the only public source of the control type and the translated caption.
        AbstractWidget widget = option.createButton(options);
        String text = widget.getMessage().getString();
        T value = option.get();
        if (widget instanceof AbstractSliderButton
            && option.values() instanceof OptionInstance.SliderableValueSet<T> slider) {
            return reply(out, KIND_SLIDER, 0, Math.clamp(slider.toSliderValue(value), 0.0, 1.0), text);
        }
        if (value instanceof Boolean on) {
            return reply(out, KIND_TOGGLE, 2, on ? 1.0 : 0.0, text);
        }
        List<T> choices = choices(option);
        return choices.isEmpty()
            ? HostQueryCodec.ERR_NOT_FOUND
            : reply(out, KIND_CHOICE, choices.size(), Math.max(0, choices.indexOf(value)), text);
    }

    private static <T> List<T> choices(OptionInstance<T> option) {
        return option.values() instanceof OptionInstance.CycleableValueSet<T> cycle
            ? cycle.valueListSupplier().getSelectedList()
            : List.of();
    }

    @SuppressWarnings("unchecked")
    private static <T> boolean set(Minecraft mc, OptionInstance<T> option, String name, double position) {
        T old = option.get();
        T value;
        if (option.createButton(mc.options) instanceof AbstractSliderButton
            && option.values() instanceof OptionInstance.SliderableValueSet<T> slider) {
            if (!accepts(KIND_SLIDER, 0, position)) {
                return false;
            }
            value = slider.fromSliderValue(position);
        } else if (old instanceof Boolean) {
            if (!accepts(KIND_TOGGLE, 2, position)) {
                return false;
            }
            value = (T) Boolean.valueOf(position == 1.0);
        } else {
            List<T> choices = choices(option);
            if (!accepts(KIND_CHOICE, choices.size(), position)) {
                return false;
            }
            value = choices.get((int) position);
        }
        if (!Objects.equals(value, old)) {
            option.set(value);
            // Vanilla does this when its video settings screen closes.
            if (name.equals("mipmapLevels") || name.equals("textureFiltering") || name.equals("maxAnisotropyBit")) {
                mc.updateMaxMipLevel(mc.options.mipmapLevels().get());
                mc.delayTextureReload();
            }
        }
        return true;
    }

    static long reply(byte[] out, int kind, int count, double position, String text) {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        int n = Mc264ClientText.utf8FloorBoundary(body, out.length - HDR_BYTES);
        long bits = Double.doubleToLongBits(position);
        PlayerOpsCodec.putLe32(out, 0, kind);
        PlayerOpsCodec.putLe32(out, 4, count);
        PlayerOpsCodec.putLe32(out, 8, (int) bits);
        PlayerOpsCodec.putLe32(out, 12, (int) (bits >>> 32));
        PlayerOpsCodec.putLe32(out, 16, body.length);
        System.arraycopy(body, 0, out, HDR_BYTES, n);
        return (long) HDR_BYTES + n;
    }

    static PlayerModelPart modelPart(String name) {
        for (PlayerModelPart part : PlayerModelPart.values()) {
            if (name.equals(MODEL_PART_PREFIX + part.getId())) {
                return part;
            }
        }
        return null;
    }

    /** Lists what vanilla's options screens show. Telemetry consent and debug-only options stay out. */
    private static OptionInstance<?> byName(Options o, String name) {
        if (name.startsWith(SOUND_PREFIX)) {
            for (SoundSource source : SoundSource.values()) {
                if (name.equals(SOUND_PREFIX + source.getName())) {
                    return o.getSoundSourceOptionInstance(source);
                }
            }
            return null;
        }
        return switch (name) {
            case "autoJump" -> o.autoJump();
            case "rotateWithMinecart" -> o.rotateWithMinecart();
            case "operatorItemsTab" -> o.operatorItemsTab();
            case "autoSuggestions" -> o.autoSuggestions();
            case "chatColors" -> o.chatColors();
            case "chatLinks" -> o.chatLinks();
            case "chatLinksPrompt" -> o.chatLinksPrompt();
            case "discrete_mouse_scroll" -> o.discreteMouseScroll();
            case "invertXMouse" -> o.invertMouseX();
            case "invertYMouse" -> o.invertMouseY();
            case "realmsNotifications" -> o.realmsNotifications();
            case "showSubtitles" -> o.showSubtitles();
            case "directionalAudio" -> o.directionalAudio();
            case "bobView" -> o.bobView();
            case "toggleCrouch" -> o.toggleCrouch();
            case "toggleSprint" -> o.toggleSprint();
            case "toggleAttack" -> o.toggleAttack();
            case "toggleUse" -> o.toggleUse();
            case "sprintWindow" -> o.sprintWindow();
            case "darkMojangStudiosBackground" -> o.darkMojangStudiosBackground();
            case "hideLightningFlashes" -> o.hideLightningFlash();
            case "hideSplashTexts" -> o.hideSplashTexts();
            case "mouseSensitivity" -> o.sensitivity();
            case "damageTiltStrength" -> o.damageTiltStrength();
            case "highContrast" -> o.highContrast();
            case "highContrastBlockOutline" -> o.highContrastBlockOutline();
            case "narratorHotkey" -> o.narratorHotkey();
            case "chatVisibility" -> o.chatVisibility();
            case "chatOpacity" -> o.chatOpacity();
            case "chatLineSpacing" -> o.chatLineSpacing();
            case "textBackgroundOpacity" -> o.textBackgroundOpacity();
            case "backgroundForChatOnly" -> o.backgroundForChatOnly();
            case "chatHeightFocused" -> o.chatHeightFocused();
            case "chatDelay" -> o.chatDelay();
            case "chatHeightUnfocused" -> o.chatHeightUnfocused();
            case "chatScale" -> o.chatScale();
            case "chatWidth" -> o.chatWidth();
            case "notificationDisplayTime" -> o.notificationDisplayTime();
            case "mainHand" -> o.mainHand();
            case "attackIndicator" -> o.attackIndicator();
            case "mouseWheelSensitivity" -> o.mouseWheelSensitivity();
            case "allowCursorChanges" -> o.allowCursorChanges();
            case "quitShortcuts" -> o.quitShortcuts();
            case "ctrlClickEmulatesRightClick" -> o.ctrlClickEmulatesRightClick();
            case "hideMatchedNames" -> o.hideMatchedNames();
            case "showAutosaveIndicator" -> o.showAutosaveIndicator();
            case "allowServerListing" -> o.allowServerListing();
            case "inGameNotification" -> o.inGameNotification();
            case "sharePresence" -> o.sharePresence();
            case "onlyShowSecureChat" -> o.onlyShowSecureChat();
            case "saveChatDrafts" -> o.saveChatDrafts();
            case "panoramaScrollSpeed" -> o.panoramaSpeed();
            case "menuBackgroundBlurriness" -> o.menuBackgroundBlurriness();
            case "musicToast" -> o.musicToast();
            case "musicFrequency" -> o.musicFrequency();
            case "ao" -> o.ambientOcclusion();
            case "biomeBlendRadius" -> o.biomeBlendRadius();
            case "chunkSectionFadeInTime" -> o.chunkSectionFadeInTime();
            case "cutoutLeaves" -> o.cutoutLeaves();
            case "enableVsync" -> o.enableVsync();
            case "entityDistanceScaling" -> o.entityDistanceScaling();
            case "entityShadows" -> o.entityShadows();
            case "forceUnicodeFont" -> o.forceUnicodeFont();
            case "japaneseGlyphVariants" -> o.japaneseGlyphVariants();
            case "fov" -> o.fov();
            case "fovEffectScale" -> o.fovEffectScale();
            case "darknessEffectScale" -> o.darknessEffectScale();
            case "glintSpeed" -> o.glintSpeed();
            case "glintStrength" -> o.glintStrength();
            case "preferredGraphicsBackend" -> o.preferredGraphicsBackend();
            case "preferDXGIPresent" -> o.preferDXGIPresent();
            case "graphicsPreset" -> o.graphicsPreset();
            case "prioritizeChunkUpdates" -> o.prioritizeChunkUpdates();
            case "fullscreen" -> o.fullscreen();
            case "exclusiveFullscreen" -> o.exclusiveFullscreen();
            case "macFullscreenMenuVisibility" -> o.macFullscreenMenuVisibility();
            case "gamma" -> o.gamma();
            case "guiScale" -> o.guiScale();
            case "maxAnisotropyBit" -> o.maxAnisotropyBit();
            case "textureFiltering" -> o.textureFiltering();
            case "maxFps" -> o.framerateLimit();
            case "improvedFog" -> o.improvedFog();
            case "improvedTransparency" -> o.improvedTransparency();
            case "inactivityFpsLimit" -> o.inactivityFpsLimit();
            case "mipmapLevels" -> o.mipmapLevels();
            case "narrator" -> o.narrator();
            case "particles" -> o.particles();
            case "reducedDebugInfo" -> o.reducedDebugInfo();
            case "renderClouds" -> o.cloudStatus();
            case "cloudRange" -> o.cloudRange();
            case "renderDistance" -> o.renderDistance();
            case "simulationDistance" -> o.simulationDistance();
            case "screenEffectScale" -> o.screenEffectScale();
            case "soundDevice" -> o.soundDevice();
            case "vignette" -> o.vignette();
            case "weatherRadius" -> o.weatherRadius();
            default -> null;
        };
    }
}
