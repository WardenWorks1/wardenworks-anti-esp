package dev.wardenworks.antiesp;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
//#if MC < 1.21.9
import net.minecraft.world.level.block.Block;
//#endif

/** The few calls that are spelled differently from one Minecraft version to the next. */
public final class Compat {
	private Compat() {
	}

	/** The world a player is in. */
	public static ServerLevel level(ServerPlayer p) {
		//#if MC >= 1.21.6
		return p.level();
		//#else
		return p.serverLevel();
		//#endif
	}

	public static int minY(LevelHeightAccessor l) {
		//#if MC >= 1.21.2
		return l.getMinY();
		//#else
		return l.getMinBuildHeight();
		//#endif
	}

	/** The top block y (inclusive). */
	public static int maxY(LevelHeightAccessor l) {
		//#if MC >= 1.21.2
		return l.getMaxY();
		//#else
		return l.getMaxBuildHeight() - 1;
		//#endif
	}

	public static int minSection(LevelHeightAccessor l) {
		//#if MC >= 1.21.2
		return l.getMinSectionY();
		//#else
		return l.getMinSection();
		//#endif
	}

	/** A full, solid block you can't see through. */
	public static boolean solid(BlockState s) {
		//#if MC >= 1.21.2
		return s.isSolidRender();
		//#else
		return s.isSolidRender(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
		//#endif
	}

	public static LevelChunkSection copy(LevelChunkSection s) {
		//#if MC >= 1.21.2
		return s.copy();
		//#else
		// The copy that comes with 1.21.1 stays tied to the real section: the first block that's new to it is added there
		// instead, and the copy ends up broken. Written out and read back in, it stands on its own.
		net.minecraft.network.FriendlyByteBuf buf = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer(s.getStates().getSerializedSize()));
		s.getStates().write(buf);
		PalettedContainer<BlockState> out = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);
		out.read(buf);
		return new LevelChunkSection(out, s.getBiomes());
		//#endif
	}

	/** A section's worth of block states, all set to one block. */
	public static PalettedContainer<BlockState> filledStates(ServerLevel level, BlockState fill) {
		//#if MC >= 1.21.9
		return new PalettedContainer<>(fill, level.palettedContainerFactory().blockStatesStrategy());
		//#else
		return new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, fill, PalettedContainer.Strategy.SECTION_STATES);
		//#endif
	}

	/** A section with these block states and the biomes of another one. */
	public static LevelChunkSection section(PalettedContainer<BlockState> states, LevelChunkSection biomesOf) {
		return new LevelChunkSection(states, biomesOf.getBiomes());
	}
}
