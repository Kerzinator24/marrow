package com.marrow.mc264;

import com.marrow.hostcore.HostQueryCodec;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.resources.SkinManager;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.PlayerModelType;
import net.minecraft.world.entity.player.PlayerSkin;

/**
 * Copies skin textures of vanilla's {@link SkinManager} into client memory for {@code Ui.player_skin}. Mods only get
 * the pixels and the arm model, never a profile, property, URL, or path.
 */
final class Mc264PlayerSkins {
    /** Sizes and results matching {@code packages/sdk/player_skin.blood}. */
    static final int SIZE = 64;
    static final int REQ_BYTES = 16;
    static final int PIXEL_BYTES = SIZE * SIZE * 4;
    static final int REPLY_BYTES = 1 + PIXEL_BYTES;
    static final int MODEL_WIDE = 1;
    static final int MODEL_SLIM = 2;

    /** More than the 80 players of a full tab list. */
    static final int MAX_CACHED = 128;
    static final int MAX_IN_FLIGHT = 8;
    private static final GpuTextureView[] NO_VIEWS = new GpuTextureView[0];

    private final Mc264Adapter adapter;
    private final PixelCache<Identifier> cache = new PixelCache<>();
    private final OwnLookup<PlayerSkin> own = new OwnLookup<>();

    Mc264PlayerSkins(Mc264Adapter adapter) {
        this.adapter = adapter;
    }

    /**
     * Drops all pixels: on a resource reload, disconnect, client close, and uninstall. Keeps the lookup of the
     * signed-in player, which holds no pixels, so that it starts at most once.
     */
    void clear() {
        cache.clear();
    }

    int generation() {
        return cache.generation();
    }

    /** Pixels by texture, with a bound on both the finished copies and those in flight. */
    static final class PixelCache<K> {
        /** An empty array marks a texture that could not be copied. */
        private final Map<K, byte[]> pixels = new LinkedHashMap<>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<K, byte[]> eldest) {
                return size() > MAX_CACHED;
            }
        };
        private final Set<K> inFlight = new HashSet<>();
        /** Changes with every {@link #clear}, so that a copy started before it is dropped. */
        private int generation;

        synchronized void clear() {
            generation++;
            pixels.clear();
            inFlight.clear();
        }

        synchronized int generation() {
            return generation;
        }

        /** Returns whether a copy of {@code key} has to start now. Callers retry while too many are in flight. */
        synchronized boolean begin(K key) {
            return !pixels.containsKey(key) && inFlight.size() < MAX_IN_FLIGHT && inFlight.add(key);
        }

        /** Stores the result of a copy, unless {@link #clear} ran since it started. */
        synchronized void finish(K key, int started, byte[] rgba) {
            if (started == generation) {
                inFlight.remove(key);
                pixels.put(key, rgba);
            }
        }

        synchronized byte[] get(K key) {
            return pixels.get(key);
        }
    }

    /** The skin lookup of the signed-in player, started at most once and only from a finished profile request. */
    static final class OwnLookup<T> {
        private boolean started;
        private Supplier<T> lookup;

        /** Returns {@code null} while {@code profile} is unfinished, and for good when it failed or is empty. */
        synchronized T get(CompletableFuture<?> profile, Function<Object, Supplier<T>> start) {
            if (!started && profile != null && profile.isDone()) {
                started = true;
                Object result = profile.isCompletedExceptionally() ? null : profile.getNow(null);
                if (result != null) {
                    lookup = start.apply(result);
                }
            }
            return lookup != null ? lookup.get() : null;
        }
    }

    /** Picks the tab list entry, else the signed-in account. Any other player has no skin and starts nothing. */
    static <T> T select(UUID uuid, Supplier<T> listed, UUID account, Supplier<T> own) {
        if (listed != null) {
            return listed.get();
        }
        return uuid.equals(account) ? own.get() : null;
    }

    static boolean isRequest(byte[] in, byte[] out) {
        return in != null && out != null && in.length == REQ_BYTES && out.length >= REPLY_BYTES;
    }

    /** Runs on the client thread with a request that passed {@link #isRequest}. */
    long handle(Minecraft mc, byte[] in, byte[] out) {
        PlayerSkin skin = skin(mc, new UUID(le64(in, 0), le64(in, 8)));
        if (skin == null || skin.body() == null || skin.body().texturePath() == null) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        Identifier path = skin.body().texturePath();
        if (cache.begin(path)) {
            int started = cache.generation();
            // As its own task, because a hook can run while vanilla is recording a render pass.
            mc.schedule(() -> copy(mc, path, started));
        }
        return reply(cache.get(path), skin.model() == PlayerModelType.SLIM, out);
    }

    static long reply(byte[] rgba, boolean slim, byte[] out) {
        if (rgba == null || rgba.length != PIXEL_BYTES) {
            return HostQueryCodec.ERR_NOT_FOUND;
        }
        out[0] = (byte) (slim ? MODEL_SLIM : MODEL_WIDE);
        System.arraycopy(rgba, 0, out, 1, PIXEL_BYTES);
        return REPLY_BYTES;
    }

    private static long le64(byte[] in, int off) {
        return Integer.toUnsignedLong(Mc264ServerMenu.le32(in, off)) | ((long) Mc264ServerMenu.le32(in, off + 4) << 32);
    }

    private PlayerSkin skin(Minecraft mc, UUID uuid) {
        ClientPacketListener connection = mc.getConnection();
        PlayerInfo info = connection != null ? connection.getPlayerInfo(uuid) : null;
        boolean listed = info != null && connection.getListedOnlinePlayers().contains(info);
        return select(uuid, listed ? info::getSkin : null, mc.getUser() != null ? mc.getUser().getProfileId() : null,
            () -> own.get(Vanilla.profileFuture(mc), result -> Vanilla.createLookup(mc.getSkinManager(), result)));
    }

    /**
     * Direct handles for the profile that vanilla requests at startup. {@code Minecraft.getGameProfile} would wait for
     * that request, and javac does not have authlib's {@code GameProfile} on the compile classpath.
     */
    static final class Vanilla {
        private static final MethodHandle PROFILE_FUTURE;
        private static final MethodHandle PROFILE;
        private static final MethodHandle CREATE_LOOKUP;

        static {
            MethodHandle future = null;
            MethodHandle profile = null;
            MethodHandle lookup = null;
            try {
                ClassLoader loader = Minecraft.class.getClassLoader();
                Class<?> result = Class.forName("com.mojang.authlib.services.ProfileResult", false, loader);
                Class<?> gameProfile = Class.forName("com.mojang.authlib.GameProfile", false, loader);
                future = MethodHandles.privateLookupIn(Minecraft.class, MethodHandles.lookup())
                    .findGetter(Minecraft.class, "profileFuture", CompletableFuture.class);
                profile = MethodHandles.publicLookup()
                    .findVirtual(result, "profile", MethodType.methodType(gameProfile));
                lookup = MethodHandles.publicLookup().findVirtual(SkinManager.class, "createLookup",
                    MethodType.methodType(Supplier.class, gameProfile, boolean.class));
            } catch (ReflectiveOperationException ex) {
                future = null;
            }
            PROFILE_FUTURE = future;
            PROFILE = profile;
            CREATE_LOOKUP = lookup;
        }

        private Vanilla() {}

        static boolean available() {
            return PROFILE_FUTURE != null && PROFILE != null && CREATE_LOOKUP != null;
        }

        static CompletableFuture<?> profileFuture(Minecraft mc) {
            if (!available()) {
                return null;
            }
            try {
                return (CompletableFuture<?>) PROFILE_FUTURE.invoke(mc);
            } catch (Throwable ex) {
                return null;
            }
        }

        /** Vanilla's own lookup of the local player: the default skin until the texture is there. */
        @SuppressWarnings("unchecked")
        static Supplier<PlayerSkin> createLookup(SkinManager manager, Object result) {
            try {
                return (Supplier<PlayerSkin>) CREATE_LOOKUP.invoke(manager, PROFILE.invoke(result), false);
            } catch (Throwable ex) {
                return null;
            }
        }
    }

    private void fail(Identifier path, int started, RuntimeException ex) {
        cache.finish(path, started, new byte[0]);
        adapter.hostRuntime().diagnostics().warn("PLAYER_SKIN_READ", "Could not read player skin " + path + ": " + ex);
    }

    /** The GPU objects of one copy, which live until the GPU has finished it. */
    private static final class Target implements AutoCloseable {
        private GpuTexture texture;
        private GpuTextureView view;
        private GpuBuffer buffer;

        void create(GpuDevice device) {
            texture = device.createTexture("marrow_player_skin",
                GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_SRC, GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, 1);
            view = device.createTextureView(texture);
            buffer = device.createBuffer(() -> "marrow_player_skin",
                GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, PIXEL_BYTES);
        }

        @Override
        public void close() {
            if (buffer != null) {
                buffer.close();
            }
            if (view != null) {
                view.close();
            }
            if (texture != null) {
                texture.close();
            }
        }
    }

    /**
     * Draws the texture into a {@code 64x64} one and reads that. Vanilla creates skins without
     * {@code USAGE_COPY_SRC}, and high resolution skins from resource packs need scaling anyway.
     */
    private void copy(Minecraft mc, Identifier path, int started) {
        if (started != cache.generation()) {
            return;
        }
        Target target = new Target();
        try {
            GpuDevice device = RenderSystem.getDevice();
            target.create(device);
            // Before the pass opens: the first lookup of a texture uploads it.
            GpuTextureView skin = mc.getTextureManager().getTexture(path).textureView();
            CommandEncoder encoder = device.createCommandEncoder();
            try (RenderPass pass = encoder.createRenderPass(
                () -> "marrow_player_skin", RenderPassLayouts.COLOR_ONLY, target.view, NO_VIEWS)) {
                RenderSystem.bindDefaultUniforms(pass);
                pass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.TRACY_BLIT, pass.activeSubpass()));
                pass.setUniform("InSampler", skin,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
                pass.draw(3, 1, 0, 0);
            }
            encoder.copyTextureToBuffer(target.texture, target.buffer, 0L, 0);
            RenderSystem.queueFencedTask(() -> read(target, path, started));
        } catch (RuntimeException ex) {
            target.close();
            fail(path, started, ex);
        }
    }

    private void read(Target target, Identifier path, int started) {
        try (target; GpuBufferSlice.MappedView view = target.buffer.map(true, false)) {
            byte[] rgba = new byte[PIXEL_BYTES];
            view.data().get(0, rgba);
            cache.finish(path, started, rgba);
        } catch (RuntimeException ex) {
            fail(path, started, ex);
        }
    }
}
