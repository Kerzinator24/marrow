package com.marrow.mc264;

import com.marrow.hostcore.HostCoreRuntime;
import com.marrow.hostcore.ScreenMetaCodec;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.CommonComponents;

/** Runs {@code Ui.client_session} requests the way vanilla's own buttons do. */
final class Mc264ClientSession {
    private Mc264ClientSession() {}

    private static boolean queued;
    private static Object queuedIn;

    /** Queues the request, because actions drain while a screen opens or a frame renders. */
    static void handle(Minecraft mc, HostCoreRuntime rt, int action, String address) {
        if (mc == null || mc.gui == null || mc.getWindow() == null) {
            return;
        }
        Object requestedIn = session(mc);
        // Disconnecting drops the client's queued tasks, so a request from an earlier session does not count.
        if (queued && queuedIn == requestedIn) {
            rt.diagnostics().warn("CLIENT_SESSION_REFUSED", "Another session request is still queued");
            return;
        }
        queued = true;
        queuedIn = requestedIn;
        mc.schedule(() -> {
            queued = false;
            queuedIn = null;
            switch (action) {
                case ScreenMetaCodec.SESSION_CONNECT -> connect(mc, rt, address);
                case ScreenMetaCodec.SESSION_DISCONNECT -> {
                    // Do not leave a session that started after the request.
                    if (requestedIn != null && session(mc) == requestedIn) {
                        disconnect(mc);
                    }
                }
                case ScreenMetaCodec.SESSION_QUIT -> mc.stop();
                default -> { }
            }
        });
    }

    /** Returns what identifies the current session: its connection, or the screen that is still connecting. */
    private static Object session(Minecraft mc) {
        if (mc.getConnection() != null) {
            return mc.getConnection().getConnection();
        }
        return mc.level != null ? mc.level : mc.gui.screen() instanceof ConnectScreen connecting ? connecting : null;
    }

    private static void connect(Minecraft mc, HostCoreRuntime rt, String address) {
        Screen current = mc.gui.screen();
        if (!mc.allowsMultiplayer() || !ServerAddress.isValidAddress(address)
            || mc.level != null || mc.getConnection() != null || mc.hasSingleplayerServer()
            || Mc264PackSyncClient.isActiveConnectingScreen(current, false)) {
            rt.diagnostics().warn("CLIENT_SESSION_REFUSED",
                "Cannot connect: invalid address, multiplayer is disabled, or a session is already active");
            return;
        }
        // Never the current screen as parent: it may belong to the mod or to a world that is already closed.
        ConnectScreen.startConnecting(new TitleScreen(), mc,
            ServerAddress.parseString(address), serverEntry(mc, address), false, null);
    }

    /** Finds the saved server, or saves a hidden one like Direct Connection, which keeps the resource pack choice. */
    private static ServerData serverEntry(Minecraft mc, String address) {
        ServerList servers = new ServerList(mc);
        servers.load();
        ServerData saved = servers.get(address);
        if (saved != null) {
            return saved;
        }
        ServerData added = new ServerData(address, address, ServerData.Type.OTHER);
        servers.add(added, true);
        servers.save();
        return added;
    }

    private static void disconnect(Minecraft mc) {
        Screen current = mc.gui.screen();
        if (current instanceof ConnectScreen) {
            for (GuiEventListener child : current.children()) {
                if (child instanceof Button button && CommonComponents.GUI_CANCEL.equals(button.getMessage())) {
                    button.onPress(new KeyEvent(0, 0, 0, false));
                    return;
                }
            }
        }
        if (mc.level != null || mc.getConnection() != null) {
            mc.getReportingContext().draftReportHandled(mc, current,
                () -> mc.disconnectFromWorld(ClientLevel.DEFAULT_QUIT_MESSAGE), true);
        }
    }
}
