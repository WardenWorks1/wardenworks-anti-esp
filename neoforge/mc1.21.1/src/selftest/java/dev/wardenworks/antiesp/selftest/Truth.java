package dev.wardenworks.antiesp.selftest;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Slow, simple, independent line-of-sight used as the "truth" in tests. It walks each line in tiny steps
 * instead of using the mod's voxel walk, and checks far more points.
 */
final class Truth {
	private Truth() {
	}

	/** Blocks you can't see through: full solid blocks, and lava. */
	static boolean solid(ServerLevel level, int x, int y, int z) {
		if (y < level.getMinBuildHeight() || y > (level.getMaxBuildHeight() - 1)) return false;
		net.minecraft.world.level.block.state.BlockState s = level.getBlockState(new BlockPos(x, y, z));
		return s.isSolidRender(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, net.minecraft.core.BlockPos.ZERO) || s.getFluidState().is(net.minecraft.tags.FluidTags.LAVA);
	}

	/**
	 * Exact version of segmentClear (every block the line touches, found from where it crosses each grid plane).
	 * Faster, for checks that need many lines. The blocks holding the two ends don't count. A line going exactly
	 * through an edge or corner of blocks gets through if some way past it is open.
	 */
	static boolean exactClear(ServerLevel level, Vec3 a, Vec3 b) {
		return exactClear(level, a, b, false);
	}

	/** strict: a line exactly through an edge or corner only gets through if every block touching it there is open. */
	static boolean exactClear(ServerLevel level, Vec3 a, Vec3 b, boolean strict) {
		int ex = floor(b.x), ey = floor(b.y), ez = floor(b.z);
		int x = floor(a.x), y = floor(a.y), z = floor(a.z);
		double[] d = {b.x - a.x, b.y - a.y, b.z - a.z};
		double[] o = {a.x, a.y, a.z};
		int[] c = {x, y, z};
		int[] step = new int[3];
		double[] next = new double[3], inc = new double[3];
		for (int k = 0; k < 3; k++) {
			step[k] = d[k] > 0 ? 1 : d[k] < 0 ? -1 : 0;
			if (step[k] == 0) {
				next[k] = Double.MAX_VALUE;
				inc[k] = Double.MAX_VALUE;
			} else {
				double edge = step[k] > 0 ? c[k] + 1 : c[k];
				next[k] = (edge - o[k]) / d[k];
				inc[k] = Math.abs(1 / d[k]);
			}
		}
		int[] end = {ex, ey, ez};
		while (true) {
			double t = Math.min(next[0], Math.min(next[1], next[2]));
			if (t > 1) return true;
			int mask = 0;
			for (int k = 0; k < 3; k++) if (next[k] - t <= 1e-9) mask |= 1 << k;
			if (Integer.bitCount(mask) > 1 && !(strict ? allAround(level, c, step, mask, end) : wayAround(level, c, step, 0, mask, end))) return false;
			for (int k = 0; k < 3; k++) {
				if ((mask & 1 << k) == 0) continue;
				c[k] += step[k];
				next[k] += inc[k];
			}
			if (c[0] == ex && c[1] == ey && c[2] == ez) return true;
			if (solid(level, c[0], c[1], c[2])) return false;
		}
	}

	/** The block reached by taking these of the steps. */
	private static boolean solidPart(ServerLevel level, int[] c, int[] step, int sub, int[] end) {
		int x = c[0] + ((sub & 1) != 0 ? step[0] : 0), y = c[1] + ((sub & 2) != 0 ? step[1] : 0), z = c[2] + ((sub & 4) != 0 ? step[2] : 0);
		if (x == end[0] && y == end[1] && z == end[2]) return false;
		return solid(level, x, y, z);
	}

	private static boolean allAround(ServerLevel level, int[] c, int[] step, int mask, int[] end) {
		for (int sub = (mask - 1) & mask; sub > 0; sub = (sub - 1) & mask) if (solidPart(level, c, step, sub, end)) return false;
		return true;
	}

	private static boolean wayAround(ServerLevel level, int[] c, int[] step, int done, int mask, int[] end) {
		if (done == mask) return true;
		for (int k = 0; k < 3; k++) {
			int bit = 1 << k;
			if ((mask & bit) == 0 || (done & bit) != 0) continue;
			int nd = done | bit;
			if (nd != mask && solidPart(level, c, step, nd, end)) continue;
			if (wayAround(level, c, step, nd, mask, end)) return true;
		}
		return false;
	}

	/** Clearly visible: a strict exact line to a point that isn't inside a solid block. */
	static boolean pointClearlyVisible(ServerLevel level, Vec3 eye, Vec3 p) {
		return !solid(level, floor(p.x), floor(p.y), floor(p.z)) && exactClear(level, eye, p, true);
	}

	/** Clearly visible: the middle of a side facing the eye (just outside it), by a strict exact line. */
	static boolean blockClearlyVisible(ServerLevel level, Vec3 eye, BlockPos pos) {
		for (Direction d : Direction.values()) {
			Vec3 n = new Vec3(d.getStepX(), d.getStepY(), d.getStepZ());
			Vec3 center = Vec3.atCenterOf(pos).add(n.scale(0.55));
			if (eye.subtract(center).dot(n) <= 0) continue;
			if (pointClearlyVisible(level, eye, center)) return true;
		}
		return false;
	}

	private static final double[] GRID = {0.05, 0.275, 0.5, 0.725, 0.95};

	/** Any point of a see-through block (5x5x5 grid inside it) visible, by exact lines? */
	static boolean cellVisibleExact(ServerLevel level, Vec3 eye, BlockPos pos) {
		if (floor(eye.x) == pos.getX() && floor(eye.y) == pos.getY() && floor(eye.z) == pos.getZ()) return true;
		for (double u : GRID) for (double v : GRID) for (double w : GRID) {
			if (exactClear(level, eye, new Vec3(pos.getX() + u, pos.getY() + v, pos.getZ() + w))) return true;
		}
		return false;
	}

	/** Any point (5x5 grid just outside each side facing the eye, with nothing solid there) visible, by exact lines? */
	static boolean blockVisibleExact(ServerLevel level, Vec3 eye, BlockPos pos) {
		if (floor(eye.x) == pos.getX() && floor(eye.y) == pos.getY() && floor(eye.z) == pos.getZ()) return true;
		for (Direction d : Direction.values()) {
			BlockPos n = pos.relative(d);
			if (solid(level, n.getX(), n.getY(), n.getZ())) continue;
			double plane = d.getAxisDirection() == Direction.AxisDirection.POSITIVE ? pos.get(d.getAxis()) + 1 : pos.get(d.getAxis());
			double e = d.getAxis().choose(eye.x, eye.y, eye.z);
			if (d.getAxisDirection() == Direction.AxisDirection.POSITIVE ? e <= plane : e >= plane) continue;
			double w = d.getAxisDirection() == Direction.AxisDirection.POSITIVE ? plane + 0.05 : plane - 0.05;
			for (double u : GRID) for (double v : GRID) {
				Vec3 p = switch (d.getAxis()) {
					case X -> new Vec3(w, pos.getY() + u, pos.getZ() + v);
					case Y -> new Vec3(pos.getX() + u, w, pos.getZ() + v);
					case Z -> new Vec3(pos.getX() + u, pos.getY() + v, w);
				};
				if (exactClear(level, eye, p)) return true;
			}
		}
		return false;
	}

	/** Like anyPartVisible, with 17 points a side instead of 5 (thin slices of a block in sight). */
	static boolean slicesVisible(ServerLevel level, Vec3 eye, BlockPos pos) {
		boolean solid = solid(level, pos.getX(), pos.getY(), pos.getZ());
		for (int i = 0; i <= 16; i++) for (int j = 0; j <= 16; j++) {
			double u = 0.01 + 0.98 * i / 16, v = 0.01 + 0.98 * j / 16;
			if (solid) {
				for (Direction d : Direction.values()) {
					BlockPos n = pos.relative(d);
					if (solid(level, n.getX(), n.getY(), n.getZ())) continue;
					double plane = d.getAxisDirection() == Direction.AxisDirection.POSITIVE ? pos.get(d.getAxis()) + 1 : pos.get(d.getAxis());
					double e = d.getAxis().choose(eye.x, eye.y, eye.z);
					if (d.getAxisDirection() == Direction.AxisDirection.POSITIVE ? e <= plane : e >= plane) continue;
					double w = d.getAxisDirection() == Direction.AxisDirection.POSITIVE ? plane + 0.01 : plane - 0.01;
					Vec3 p = switch (d.getAxis()) {
						case X -> new Vec3(w, pos.getY() + u, pos.getZ() + v);
						case Y -> new Vec3(pos.getX() + u, w, pos.getZ() + v);
						case Z -> new Vec3(pos.getX() + u, pos.getY() + v, w);
					};
					if (exactClear(level, eye, p)) return true;
				}
			} else {
				for (int k = 0; k <= 16; k++) {
					if (exactClear(level, eye, new Vec3(pos.getX() + u, pos.getY() + v, pos.getZ() + 0.01 + 0.98 * k / 16))) return true;
				}
			}
		}
		return false;
	}

	/** Could the eye see any part of this block, whatever it is? */
	static boolean anyPartVisible(ServerLevel level, Vec3 eye, BlockPos pos) {
		return solid(level, pos.getX(), pos.getY(), pos.getZ()) ? blockVisibleExact(level, eye, pos) : cellVisibleExact(level, eye, pos);
	}

	static boolean segmentClear(ServerLevel level, Vec3 a, Vec3 b) {
		int sx = floor(a.x), sy = floor(a.y), sz = floor(a.z);
		int ex = floor(b.x), ey = floor(b.y), ez = floor(b.z);
		double len = a.distanceTo(b);
		int n = Math.max(2, (int) (len / 0.02));
		int lx = Integer.MIN_VALUE, ly = 0, lz = 0;
		for (int i = 1; i < n; i++) {
			double t = i / (double) n;
			int x = floor(a.x + (b.x - a.x) * t), y = floor(a.y + (b.y - a.y) * t), z = floor(a.z + (b.z - a.z) * t);
			if (x == lx && y == ly && z == lz) continue;
			lx = x;
			ly = y;
			lz = z;
			if ((x == sx && y == sy && z == sz) || (x == ex && y == ey && z == ez)) continue;
			if (solid(level, x, y, z)) return false;
		}
		return true;
	}

	/** Any of 5x5x5 points of the box visible from the eye? Points inside blocks don't count. */
	static boolean boxVisible(ServerLevel level, Vec3 eye, AABB box) {
		for (int i = 0; i <= 4; i++) {
			for (int j = 0; j <= 4; j++) {
				for (int k = 0; k <= 4; k++) {
					Vec3 p = new Vec3(box.minX + (box.maxX - box.minX) * i / 4.0, box.minY + (box.maxY - box.minY) * j / 4.0,
							box.minZ + (box.maxZ - box.minZ) * k / 4.0);
					if (solid(level, floor(p.x), floor(p.y), floor(p.z))) continue;
					if (segmentClear(level, eye, p)) return true;
				}
			}
		}
		return false;
	}

	static boolean pointVisible(ServerLevel level, Vec3 eye, Vec3 p) {
		return !solid(level, floor(p.x), floor(p.y), floor(p.z)) && segmentClear(level, eye, p);
	}

	/** Any point (5x5 grid, just outside the face) of any face visible? */
	static boolean blockVisible(ServerLevel level, Vec3 eye, BlockPos pos, boolean centersOnly) {
		for (Direction d : Direction.values()) {
			Vec3 n = new Vec3(d.getStepX(), d.getStepY(), d.getStepZ());
			Vec3 center = Vec3.atCenterOf(pos).add(n.scale(0.55));
			if (eye.subtract(center).dot(n) <= 0) continue;
			if (centersOnly) {
				if (pointVisible(level, eye, center)) return true;
				continue;
			}
			for (int i = 0; i <= 4; i++) {
				for (int j = 0; j <= 4; j++) {
					double u = 0.05 + 0.9 * i / 4.0, v = 0.05 + 0.9 * j / 4.0;
					Vec3 p;
					if (d.getAxis() == Direction.Axis.X) p = new Vec3(center.x, pos.getY() + u, pos.getZ() + v);
					else if (d.getAxis() == Direction.Axis.Y) p = new Vec3(pos.getX() + u, center.y, pos.getZ() + v);
					else p = new Vec3(pos.getX() + u, pos.getY() + v, center.z);
					if (pointVisible(level, eye, p)) return true;
				}
			}
		}
		return false;
	}

	static int floor(double v) {
		return (int) Math.floor(v);
	}
}
