package dev.wardenworks.antiesp.core;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Arrays;
import java.util.Map;
import org.jetbrains.annotations.Nullable;

/**
 * Everything that can be seen from one spot, worked out in one go.
 *
 * Instead of a line per block, whole beams go out from the eye: a beam is a rectangle of directions, followed one layer
 * of blocks at a time. As long as every block it passes in a layer is see-through it goes on in one piece, so a big open
 * cave costs next to nothing. Where part of the layer is solid the beam is cut along the edges of those blocks: the
 * parts that hit something end there, the rest goes on. The cuts follow the blocks exactly, so what's marked really is in
 * sight, and nothing between two lines is missed.
 *
 * Directions: six cube faces (the main axis A and its sign), four quarters each. Inside a quarter everything is counted
 * away from the eye, so all numbers only go up: a direction is (1, u, v) with u and v from 0 to 1, layer k of blocks lies
 * between the distances k - fa and k + 1 - fa along A, and there a beam covers fb + u * distance along B (same for C).
 *
 * One of these belongs to one thread. It reads the world map while the server goes on changing it, so it only takes what's
 * worked out already (a chunk without an answer counts as solid ground, and as blind: see there).
 */
final class Beams {
	/** Blocks a beam may be wide before it's split in two (a row of a layer has to fit in an int). */
	private static final int WIDE = 16;
	/** Blocks touched by less than this (in blocks) don't count. */
	private static final double E = 1e-7;
	/**
	 * Beams thinner than this are let go: `thinNear` is a part of the distance, further out it's `thinFar` blocks. With the
	 * margin and the patches 0.02% to 0.05% of what's in sight is missed after one look, and close to nothing after a few
	 * steps. The fine ones are for someone standing still: slower, and even less is missed.
	 */
	private static final double THIN = 0.02, THIN_FAR = 0.4, FINE = 0.003, FINE_FAR = 0.05;
	/** Beam steps after which a look gets coarser, and after which it stops (a normal one takes 1 to 20 thousand). */
	private static final int LONG = 150_000, TOO_LONG = 500_000;

	// ---------------------------------------------------------------- the world around the eye

	/** Per section around the eye: where its bits start in see/hid/seen, 0 when it wasn't needed yet. */
	private int[] grid = new int[0];
	/** The grid: gw x gw sections wide from (gx0, gz0) on, and `layers` high from section `lowest` on. */
	private int gw, gx0, gz0, lowest, layers;
	private int minSection, sections, minY, topHidden;
	private int[] touched = new int[256];
	/** The chunks under the grid, looked up when they're needed. */
	private CaveMap.Known[] under = new CaveMap.Known[0];
	private static final CaveMap.Known UNKNOWN = new CaveMap.Known(0, new long[0][]);
	/** Per loaded section (its number is its start / 64): the section's key. */
	long[] keys = new long[256];
	/** Sections loaded, from FIRST on. */
	int count = FIRST;
	static final int FIRST = 2;
	/** See-through blocks, hidden blocks, and hidden blocks in sight. */
	long[] see = new long[256 * 64], hid = new long[256 * 64], seen = new long[256 * 64];
	/** The bits used for what's above and below the world. (The first 64 words stay empty: solid, nothing hidden.) */
	private static final int AIR = 64;
	/** Most sections the arrays keep room for once a look is done. */
	private static final int KEEP = 4096;
	private CaveMap map;
	/** Chunks the look ran into that aren't known yet. */
	private LongOpenHashSet blind;
	/** What the player has already, per section. */
	private Map<Long, long[]> shown;
	private int work;

	Beams() {
		Arrays.fill(see, AIR, AIR + 64, -1L);
	}

	private void begin(CaveMap m, double ex, double ey, double ez, double max, int spare) {
		// Forget what the last look used.
		for (int i = FIRST; i < count; i++) grid[touched[i]] = 0;
		count = FIRST;
		if (keys.length > KEEP) shrink();
		map = m;
		int r = (int) Math.ceil(max / 16) + 1 + (spare + 16 >> 4), w = 2 * r + 1;
		// One layer of air under the world and one over it, more when the eye itself is out there.
		int at = Keys.floor(ey) >> 4, low = Math.min(m.minSection, at) - 1, high = Math.max(m.minSection + m.sectionCount - 1, at) + 1;
		if (w != gw || low != lowest || high - low + 1 != layers || minSection != m.minSection || sections != m.sectionCount) {
			gw = w;
			lowest = low;
			layers = high - low + 1;
			minSection = m.minSection;
			sections = m.sectionCount;
			int size = w * w, n = size * layers, from = (minSection - low) * size, to = from + sections * size;
			if (grid.length < n) grid = new int[n];
			Arrays.fill(grid, 0, from, AIR);
			Arrays.fill(grid, from, to, 0);
			Arrays.fill(grid, to, n, AIR);
			under = new CaveMap.Known[size];
		} else {
			Arrays.fill(under, null);
		}
		gx0 = (Keys.floor(ex) >> 4) - r;
		gz0 = (Keys.floor(ez) >> 4) - r;
		minY = m.minY;
		topHidden = m.topHidden;
		doorsReady = false;
		work = 0;
	}

	/** After a look that needed a lot: back to a normal size. */
	private void shrink() {
		keys = new long[KEEP / 4];
		touched = new int[KEEP / 4];
		had = new long[KEEP / 4][];
		see = Arrays.copyOf(see, KEEP / 4 * 64);
		hid = new long[KEEP / 4 * 64];
		seen = new long[KEEP / 4 * 64];
		grown = new long[0];
		next = new long[0];
		isActive = new boolean[256];
	}

	/** The chunk under this spot of the grid. */
	private CaveMap.Known chunk(int i) {
		CaveMap.Known k = under[i];
		if (k == null) {
			k = map.chunk(Keys.chunk(i % gw + gx0, i / gw + gz0));
			under[i] = k = k == null ? UNKNOWN : k;
		}
		return k;
	}

	private int load(int g) {
		int n = count++;
		if (n == keys.length) {
			keys = Arrays.copyOf(keys, n * 2);
			touched = Arrays.copyOf(touched, n * 2);
			see = Arrays.copyOf(see, n * 128);
			hid = Arrays.copyOf(hid, n * 128);
			seen = Arrays.copyOf(seen, n * 128);
			had = Arrays.copyOf(had, n * 2);
		}
		int size = gw * gw, sx = g % gw + gx0, sz = g / gw % gw + gz0, sy = g / size + lowest, s = sy - minSection;
		touched[n] = g;
		keys[n] = Keys.section(sx, sy, sz);
		int b = n * 64;
		CaveMap.Known k = chunk(g % size);
		CaveMap.ChunkCaves c = k.caves;
		long[] h = null;
		if (c == null) {
			blind.add(Keys.chunk(sx, sz));
			Arrays.fill(see, b, b + 64, 0);
		} else {
			System.arraycopy(k.see[s], 0, see, b, 64);
			h = c.hideable[s];
		}
		if (h == null) Arrays.fill(hid, b, b + 64, 0);
		else System.arraycopy(h, 0, hid, b, 64);
		Arrays.fill(seen, b, b + 64, 0);
		had[n] = h == null ? null : shown.get(keys[n]);
		grid[g] = b;
		return b;
	}

	// ---------------------------------------------------------------- the look

	/** Of the quarter being looked at: the main axis (0 x, 1 y, 2 z), signs, the eye's block and where in it the eye is. */
	private int axis, quarter, sa, sb, sc, ba, bb, bc;
	private double fa, fb, fc, max, thinNear, thinFar;
	/** How far a step along A, B and C moves in a section's bits (as a shift), and a section further in the grid. */
	private int ha, hb, hc, ga, gb, gc, g0;
	private double eyeX, eyeY, eyeZ;

	/** Beams still to follow, five numbers each: u from, u to, v from, v to, layer. */
	private double[] stack = new double[1024];
	private int top;

	private void push(double u0, double u1, double v0, double v1, int k) {
		double[] s = stack;
		if (top + 5 > s.length) s = stack = Arrays.copyOf(s, s.length * 2);
		s[top] = u0;
		s[top + 1] = u1;
		s[top + 2] = v0;
		s[top + 3] = v1;
		s[top + 4] = k;
		top += 5;
	}

	/**
	 * Everything hidden that can be seen from here, up to `max` blocks away. `spare`: how far past that the margin and the
	 * patches may go afterwards. Chunks it ran into without knowing them go into `blind`.
	 */
	void look(CaveMap m, double ex, double ey, double ez, double max, int spare, boolean fine, Map<Long, long[]> shown, LongOpenHashSet blind) {
		this.shown = shown;
		this.blind = blind;
		thinNear = fine ? FINE : THIN;
		thinFar = fine ? FINE_FAR : THIN_FAR;
		begin(m, ex, ey, ez, max, spare);
		eyeX = ex;
		eyeY = ey;
		eyeZ = ez;
		this.max = max;
		int stepY = gw * gw, stepZ = gw;
		g0 = -lowest * stepY - gz0 * stepZ - gx0;
		// Too far over or under everything that's hidden.
		if (topHidden == Integer.MIN_VALUE || ey > topHidden + 1 + max || ey < minY - max) return;
		for (axis = 0; axis < 3; axis++) {
			// x: B is y, C is z. y: B is z, C is x. z: B is y, C is x.
			double a = axis == 0 ? ex : axis == 1 ? ey : ez, b = axis == 1 ? ez : ey, c = axis == 0 ? ez : ex;
			ha = axis == 0 ? 0 : axis == 1 ? 8 : 4;
			hb = axis == 1 ? 4 : 8;
			hc = axis == 0 ? 4 : 0;
			ga = axis == 0 ? 1 : axis == 1 ? stepY : stepZ;
			gb = axis == 1 ? stepZ : stepY;
			gc = axis == 0 ? stepZ : 1;
			ba = Keys.floor(a);
			bb = Keys.floor(b);
			bc = Keys.floor(c);
			for (int q = 0; q < 8; q++) {
				quarter = axis * 8 + q;
				sa = (q & 1) == 0 ? 1 : -1;
				sb = (q & 2) == 0 ? 1 : -1;
				sc = (q & 4) == 0 ? 1 : -1;
				fa = sa > 0 ? a - ba : ba + 1 - a;
				fb = sb > 0 ? b - bb : bb + 1 - b;
				fc = sc > 0 ? c - bc : bc + 1 - c;
				top = 0;
				push(0, 1, 0, 1, 0);
				follow();
			}
		}
	}

	/** The layer the beam is in: per row along B (from row rn0), a bit per block along C (from column rm0) that's solid. */
	private final int[] rows = new int[WIDE + 2];
	private final int[] marks = new int[WIDE + 2];
	private int rn0, rm0, layer, wa;
	private double d0, d1, i0, i1, thin;

	private void follow() {
		final int[] rows = this.rows, marks = this.marks;
		final double fb = this.fb, fc = this.fc, fa = this.fa, max = this.max;
		while (top > 0) {
			top -= 5;
			double u0 = stack[top], u1 = stack[top + 1], v0 = stack[top + 2], v1 = stack[top + 3];
			int k = (int) stack[top + 4], until = -1;
			double a = k == 0 ? 0 : k - fa;
			// The rows and columns it comes into the layer through: n0 to p1, m0 to q1.
			int n0 = (int) (fb + u0 * a + E), p1 = Math.max(n0, (int) (fb + u1 * a - E));
			int m0 = (int) (fc + v0 * a + E), q1 = Math.max(m0, (int) (fc + v1 * a - E));
			while (a <= max) {
				double b = k + 1 - fa;
				if (b < 1e-6) {
					k++;
					continue;
				}
				// And those it leaves it through: p0 to n1, q0 to m1. In between it only moves outwards.
				int p0 = Math.max(n0, (int) (fb + u0 * b + E)), n1 = Math.max(p1, (int) (fb + u1 * b - E));
				int q0 = Math.max(m0, (int) (fc + v0 * b + E)), m1 = Math.max(q1, (int) (fc + v1 * b - E));
				if (p0 > n1) p0 = n1;
				if (q0 > m1) q0 = m1;
				if (n1 - n0 >= WIDE) {
					double mid = (u0 + u1) / 2;
					push(mid, u1, v0, v1, k);
					u1 = mid;
					p1 = Math.max(n0, (int) (fb + u1 * a - E));
					until = -1;
					continue;
				}
				if (m1 - m0 >= WIDE) {
					double mid = (v0 + v1) / 2;
					push(u0, u1, mid, v1, k);
					v1 = mid;
					q1 = Math.max(m0, (int) (fc + v1 * a - E));
					until = -1;
					continue;
				}
				if (++work >= LONG) {
					// A look like that is for something odd (a huge grid, say): never mind the finest gaps.
					if (work >= TOO_LONG) {
						top = 0;
						return;
					}
					thinNear = 3 * THIN;
					thinFar = 3 * THIN_FAR;
				}
				int wa = ba + sa * k;
				if (axis == 1 ? sa > 0 ? wa > topHidden : wa < minY : sb > 0 ? bb + n0 > topHidden : bb - n0 < minY) break;
				this.wa = wa;
				// Going from one block to the one across the corner, a thin beam only passes one of the two next to both.
				boolean skipB = n1 > p1 && q0 > m0 && (n1 - fb) * v0 >= (q0 - fc) * u1;
				boolean skipC = m1 > q1 && p0 > n0 && (m1 - fc) * u0 >= (p0 - fb) * v1;
				int any = 0;
				boolean dry;
				if (n1 - n0 <= 1 && m1 - m0 <= 1) {
					// Up to four blocks, one by one.
					int ia = (wa & 15) << ha, gg = g0 + (wa >> 4) * ga;
					int w00 = 0, i00, r0 = 0, r1 = 0;
					long h = 0;
					// The block it comes in through.
					int wb = bb + sb * n0, wc = bc + sc * m0;
					int ib = ia | (wb & 15) << hb, gn = gg + (wb >> 4) * gb, i = ib | (wc & 15) << hc, g = gn + (wc >> 4) * gc, s = grid[g];
					if (s == 0) s = load(g);
					int w = s + (i >> 6);
					long bit = 1L << i, t = hid[w] & bit;
					boolean o00 = (see[w] & bit) != 0 || k == 0;
					if (t != 0) seen[w] |= t;
					h |= t;
					if (!o00) r0 = 1;
					boolean o01 = false, o10 = false;
					if (m1 > m0) {
						int wc1 = wc + sc;
						i = ib | (wc1 & 15) << hc;
						g = gn + (wc1 >> 4) * gc;
						s = grid[g];
						if (s == 0) s = load(g);
						w = s + (i >> 6);
						bit = 1L << i;
						if (!skipC) {
							o01 = (see[w] & bit) != 0;
							if (!o01) r0 |= 2;
							if (q1 > m0 || o00) {
								t = hid[w] & bit;
								if (t != 0) seen[w] |= t;
								h |= t;
							}
						}
					}
					if (n1 > n0) {
						int wb1 = wb + sb;
						ib = ia | (wb1 & 15) << hb;
						gn = gg + (wb1 >> 4) * gb;
						if (!skipB) {
							i = ib | (wc & 15) << hc;
							g = gn + (wc >> 4) * gc;
							s = grid[g];
							if (s == 0) s = load(g);
							w = s + (i >> 6);
							bit = 1L << i;
							o10 = (see[w] & bit) != 0;
							if (!o10) r1 = 1;
							if (p1 > n0 || o00) {
								t = hid[w] & bit;
								if (t != 0) seen[w] |= t;
								h |= t;
							}
						}
						if (m1 > m0) {
							int wc1 = wc + sc;
							i = ib | (wc1 & 15) << hc;
							g = gn + (wc1 >> 4) * gc;
							s = grid[g];
							if (s == 0) s = load(g);
							w = s + (i >> 6);
							bit = 1L << i;
							if ((see[w] & bit) == 0) r1 |= 2;
							if ((p1 > n0 && q1 > m0) || (o01 && (q1 > m0 || o00)) || (o10 && (p1 > n0 || o00))) {
								t = hid[w] & bit;
								if (t != 0) seen[w] |= t;
								h |= t;
							}
						}
					}
					rows[0] = r0;
					rows[1] = r1;
					any = r0 | r1;
					dry = h == 0;
				} else {
					any = fetch(n0, n1, m0, m1);
					int all = (1 << m1 - m0 + 1) - 1, in = (1 << q1 - m0 + 1) - 1, last = n1 - n0;
					if (k == 0) rows[0] &= ~1; // the eye's own block doesn't count
					if (skipB) rows[last] &= ~1;
					if (skipC) rows[0] &= ~(1 << m1 - m0);
					if (any == 0) {
						for (int i = 0; i <= last; i++) marks[i] = all;
					} else {
						// In sight: what it comes in through, and one step on along B, along C or both, through see-through blocks.
						int before = 0, stepC = 0;
						any = 0;
						for (int i = 0; i <= last; i++) {
							int solid = rows[i], open = ~solid & all, ent = i <= p1 - n0 ? in : 0;
							any |= solid;
							int e = ent & open, rb = before, c = e << 1, d = (rb & open) << 1 | stepC;
							marks[i] = (ent | rb | c | d) & all;
							before = e;
							stepC = c & open;
						}
					}
					if (skipB) marks[last] &= ~1;
					if (skipC) marks[0] &= ~(1 << m1 - m0);
					dry = !mark(n0, n1, m0, m1);
				}
				if (any != 0) {
					rn0 = n0;
					rm0 = m0;
					layer = k;
					d0 = a;
					d1 = b;
					i0 = a > 0 ? 1 / a : 1e9;
					i1 = 1 / b;
					thin = Math.min(thinNear, thinFar / Math.max(a, 1));
					cut(u0, u1, v0, v1);
					break;
				}
				k++;
				if (dry && k > until) {
					// Nothing hidden here: only on if there's a way into something hidden further on.
					if (!doors(u0, u1, v0, v1, k)) break;
					until = doorFar;
					if (doorU0 > u0 || doorU1 < u1 || doorV0 > v0 || doorV1 < v1) {
						u0 = Math.max(u0, doorU0);
						u1 = Math.min(u1, doorU1);
						v0 = Math.max(v0, doorV0);
						v1 = Math.min(v1, doorV1);
						n0 = (int) (fb + u0 * b + E);
						p1 = Math.max(n0, (int) (fb + u1 * b - E));
						m0 = (int) (fc + v0 * b + E);
						q1 = Math.max(m0, (int) (fc + v1 * b - E));
						a = b;
						continue;
					}
				}
				a = b;
				n0 = p0;
				p1 = n1;
				m0 = q0;
				q1 = m1;
			}
		}
	}

	/** This part of the beam has nothing solid in this layer: on to the next one. */
	private void pass(double u0, double u1, double v0, double v1) {
		if (u1 - u0 >= thin && v1 - v0 >= thin) push(u0, u1, v0, v1, layer + 1);
	}

	/** Cuts the beam along the solid blocks of this layer: what gets past them goes on in the next one. */
	private void cut(double u0, double u1, double v0, double v1) {
		final int[] rows = this.rows;
		final double thin = this.thin;
		while (true) {
			if (u1 - u0 < thin || v1 - v0 < thin) return;
			int n0 = (int) (fb + u0 * d0 + E), n1 = Math.max(n0, (int) (fb + u1 * d1 - E));
			int m0 = (int) (fc + v0 * d0 + E), m1 = Math.max(m0, (int) (fc + v1 * d1 - E));
			int all = (1 << m1 - m0 + 1) - 1, shift = m0 - rm0;
			int any = 0, every = all, first = -1, last = -1, full = -1;
			for (int n = n0; n <= n1; n++) {
				int s = rows[n - rn0] >>> shift & all;
				any |= s;
				every &= s;
				if (s == 0) continue;
				if (first < 0) first = n;
				last = n;
				if (s == all) full = n;
			}
			if (any == 0) {
				pass(u0, u1, v0, v1);
				return;
			}
			// A row that's solid all along: everything that touches it stops.
			if (full >= 0) {
				int low = full;
				while (low > n0 && (rows[low - 1 - rn0] >>> shift & all) == all) low--;
				double lo = (low - fb) * i1, hi = (full + 1 - fb) * i0;
				if (u1 - hi >= thin) {
					if (lo - u0 >= thin) cut(hi, u1, v0, v1);
					else {
						u0 = hi;
						continue;
					}
				}
				u1 = lo;
				continue;
			}
			if (every != 0) {
				int m = m0 + 31 - Integer.numberOfLeadingZeros(every), low = m;
				while (low > m0 && (every >>> low - 1 - m0 & 1) != 0) low--;
				double lo = (low - fc) * i1, hi = (m + 1 - fc) * i0;
				if (v1 - hi >= thin) {
					if (lo - v0 >= thin) cut(u0, u1, hi, v1);
					else {
						v0 = hi;
						continue;
					}
				}
				v1 = lo;
				continue;
			}
			// Where it comes into the layer it's solid all over: that's the end of it.
			int p1 = Math.max(n0, (int) (fb + u1 * d0 - E)), q1 = Math.max(m0, (int) (fc + v1 * d0 - E));
			if (solid(n0, p1, m0, q1)) return;
			// Parts that pass by all the solid blocks go on in one piece.
			double to = (first - fb) * i1, from = (last + 1 - fb) * i0;
			boolean some = false;
			if (to - u0 >= thin) {
				pass(u0, to, v0, v1);
				u0 = to;
				some = true;
			}
			if (u1 - from >= thin) {
				pass(from, u1, v0, v1);
				u1 = from;
				some = true;
			}
			to = (m0 + Integer.numberOfTrailingZeros(any) - fc) * i1;
			from = (m0 + 32 - Integer.numberOfLeadingZeros(any) - fc) * i0;
			if (to - v0 >= thin) {
				pass(u0, u1, v0, to);
				v0 = to;
				some = true;
			}
			if (v1 - from >= thin) {
				pass(u0, u1, from, v1);
				v1 = from;
				some = true;
			}
			if (some) continue;
			// In two, at the edge of a block closest to the middle.
			double mid = (u0 + u1) / 2, off = mid - u0 - thin, at = 0;
			boolean cutU = false, cutV = false;
			for (int n = n0 + 1; n <= n1; n++) {
				double e = (n - fb) * i1, o = Math.abs(e - mid);
				if (o < off) {
					off = o;
					at = e;
					cutU = true;
				}
				e = (n - fb) * i0;
				o = Math.abs(e - mid);
				if (o < off) {
					off = o;
					at = e;
					cutU = true;
				}
			}
			if (!cutU || m1 - m0 > n1 - n0) {
				mid = (v0 + v1) / 2;
				off = mid - v0 - thin;
				for (int m = m0 + 1; m <= m1; m++) {
					double e = (m - fc) * i1, o = Math.abs(e - mid);
					if (o < off) {
						off = o;
						at = e;
						cutV = true;
					}
					e = (m - fc) * i0;
					o = Math.abs(e - mid);
					if (o < off) {
						off = o;
						at = e;
						cutV = true;
					}
				}
			}
			if (cutV) {
				cut(u0, u1, at, v1);
				v1 = at;
				continue;
			}
			if (cutU) {
				cut(at, u1, v0, v1);
				u1 = at;
				continue;
			}
			// Every line in it goes through the same blocks, but for a sliver at its edges: leave that off.
			corner(u0, u1, v0, v1);
			return;
		}
	}

	private boolean open(int n, int m) {
		return n >= rn0 && m >= rm0 && (rows[n - rn0] >>> m - rm0 & 1) == 0;
	}

	private boolean solid(int n0, int n1, int m0, int m1) {
		int all = (1 << m1 - m0 + 1) - 1, shift = m0 - rm0;
		for (int n = n0; n <= n1; n++) if ((rows[n - rn0] >>> shift & all) != all) return false;
		return true;
	}

	/**
	 * What's left when a beam can't be cut at the edge of a block any more: every line in it goes from one block to the
	 * one across the corner, by the one or the other block next to both. When one of those two is solid, the lines on one
	 * side of a slanted line get past it: that part goes on in a few strips.
	 */
	private void corner(double u0, double u1, double v0, double v1) {
		// The middle line says which blocks it's about.
		double u = (u0 + u1) / 2, v = (v0 + v1) / 2;
		int n0 = (int) (fb + u * d0), n1 = (int) (fb + u * d1), m0 = (int) (fc + v * d0), m1 = (int) (fc + v * d1);
		if (n0 != n1) {
			u0 = Math.max(u0, (n1 - fb) * i1);
			u1 = Math.min(u1, (n1 - fb) * i0);
		} else {
			u0 = Math.max(u0, (n0 - fb) * i0);
			u1 = Math.min(u1, (n0 + 1 - fb) * i1);
		}
		if (m0 != m1) {
			v0 = Math.max(v0, (m1 - fc) * i1);
			v1 = Math.min(v1, (m1 - fc) * i0);
		} else {
			v0 = Math.max(v0, (m0 - fc) * i0);
			v1 = Math.min(v1, (m0 + 1 - fc) * i1);
		}
		if (u1 - u0 < thin || v1 - v0 < thin) return;
		if (!open(n0, m0) || !open(n1, m1)) return;
		if (n0 == n1 || m0 == m1) {
			pass(u0, u1, v0, v1);
			return;
		}
		double pb = n1 - fb, pc = m1 - fc;
		// Lines with u * pc > v * pb go over to the next row first (by n1, m0), the others to the next column (by n0, m1).
		boolean rowFirst = u1 * pc > v0 * pb, colFirst = u0 * pc < v1 * pb;
		boolean byRow = open(n1, m0), byCol = open(n0, m1);
		if ((!rowFirst || byRow) && (!colFirst || byCol)) {
			pass(u0, u1, v0, v1);
			return;
		}
		if (!(rowFirst && byRow) && !(colFirst && byCol)) return;
		// v = s * u is where it changes.
		double s = pc / pb;
		double lo = Math.max(u0, v0 / s), hi = Math.min(u1, v1 / s);
		int n = Math.max(1, Math.min(6, (int) (Math.min(hi - lo, (hi - lo) * s) / (3 * thin))));
		double w = (hi - lo) / (n + 1);
		if (byRow) {
			// Below that line.
			if (u1 > hi) pass(hi, u1, v0, v1);
			for (int i = 1; i <= n; i++) pass(lo + w * i, i == n ? hi : lo + w * (i + 1), v0, s * (lo + w * i));
		} else {
			if (lo > u0) pass(u0, lo, v0, v1);
			for (int i = 0; i < n; i++) pass(lo + w * i, lo + w * (i + 1), s * (lo + w * (i + 1)), v1);
		}
	}

	// ---------------------------------------------------------------- ways in

	/** Per quarter, a grid over its directions: how far away the furthest cave entrance in that direction is (in layers). */
	private static final int DOORS = 32;
	private final short[] door = new short[24 * DOORS * DOORS];
	private boolean doorsReady;
	private int doorFar;
	private double doorU0, doorU1, doorV0, doorV1;

	/** Is there a cave entrance further on than layer k in this beam? Then door* say how far and in what part of it. */
	private boolean doors(double u0, double u1, double v0, double v1, int k) {
		if (!doorsReady) findDoors();
		int i0 = (int) (u0 * DOORS), i1 = Math.min(DOORS - 1, (int) (u1 * DOORS)), j0 = (int) (v0 * DOORS), j1 = Math.min(DOORS - 1, (int) (v1 * DOORS));
		int far = 0, a0 = DOORS, a1 = -1, b0 = DOORS, b1 = -1;
		for (int i = i0; i <= i1; i++) {
			int at = (quarter * DOORS + i) * DOORS;
			for (int j = j0; j <= j1; j++) {
				int d = door[at + j];
				if (d < k) continue;
				if (d > far) far = d;
				if (i < a0) a0 = i;
				a1 = i;
				if (j < b0) b0 = j;
				if (j > b1) b1 = j;
			}
		}
		if (a1 < 0) return false;
		doorFar = far;
		doorU0 = (double) a0 / DOORS;
		doorU1 = (double) (a1 + 1) / DOORS;
		doorV0 = (double) b0 / DOORS;
		doorV1 = (double) (b1 + 1) / DOORS;
		return true;
	}

	private void findDoors() {
		doorsReady = true;
		Arrays.fill(door, (short) 0);
		int r = (int) Math.ceil(max / 16), mid = gw / 2;
		for (int z = mid - r; z <= mid + r; z++) {
			for (int x = mid - r; x <= mid + r; x++) {
				CaveMap.ChunkCaves c = chunk(z * gw + x).caves;
				if (c != null) for (long e : c.entrances) door(Keys.x(e), Keys.y(e), Keys.z(e));
			}
		}
	}

	private void door(int x, int y, int z) {
		double x0 = x - eyeX, y0 = y - eyeY, z0 = z - eyeZ;
		for (int axis = 0; axis < 3; axis++) {
			double a = axis == 0 ? x0 : axis == 1 ? y0 : z0, b = axis == 1 ? z0 : y0, c = axis == 0 ? z0 : x0;
			for (int sa = 0; sa < 2; sa++) {
				double a0 = sa == 0 ? a : -a - 1, a1 = a0 + 1;
				if (a1 <= 0 || a0 > max) continue;
				double near = 1 / Math.max(a0, 0.01), far = 1 / a1;
				for (int sb = 0; sb < 2; sb++) {
					double b0 = sb == 0 ? b : -b - 1, b1 = b0 + 1;
					if (b1 <= 0 || b0 > a1) continue;
					for (int sc = 0; sc < 2; sc++) {
						double c0 = sc == 0 ? c : -c - 1, c1 = c0 + 1;
						if (c1 <= 0 || c0 > a1) continue;
						int i0 = b0 <= 0 ? 0 : (int) (b0 * far * DOORS), i1 = (int) Math.min(DOORS - 1, b1 * near * DOORS);
						int j0 = c0 <= 0 ? 0 : (int) (c0 * far * DOORS), j1 = (int) Math.min(DOORS - 1, c1 * near * DOORS);
						short k = (short) (a1 + 2);
						for (int i = i0; i <= i1; i++) {
							int at = ((axis * 8 + sa + 2 * sb + 4 * sc) * DOORS + i) * DOORS;
							for (int j = j0; j <= j1; j++) if (door[at + j] < k) door[at + j] = k;
						}
					}
				}
			}
		}
	}

	// ---------------------------------------------------------------- rows of blocks

	private static final long EVERY = 0x0001_0001_0001_0001L, GATHER = 1L << 48 | 1L << 33 | 1L << 18 | 1L << 3, SPREAD = 1L | 1L << 15 | 1L << 30 | 1L << 45;

	private int base(int a, int b, int c) {
		int g = g0 + a * ga + b * gb + c * gc, s = grid[g];
		return s != 0 ? s : load(g);
	}

	/** The 16 blocks along C at this spot of a section, lowest first. */
	private int row(long[] from, int base, int a, int b) {
		int i = a << ha | b << hb, w = base + (i >> 6);
		if (hc == 0) return (int) (from[w] >>> i) & 0xFFFF;
		int r = 0;
		for (int j = 0; j < 4; j++) r |= (int) ((from[w + j] >>> a & EVERY) * GATHER >>> 48 & 15) << (j << 2);
		return r;
	}

	/** Reads which blocks of the layer are solid into `rows`. Returns the columns with any. */
	private int fetch(int n0, int n1, int m0, int m1) {
		int width = m1 - m0 + 1, mask = (1 << width) - 1;
		int c0 = sc > 0 ? bc + m0 : bc - m1, c1 = c0 + width - 1;
		int any = 0, csb = Integer.MIN_VALUE, lo = 0, hi = 0;
		boolean two = c0 >> 4 != c1 >> 4;
		for (int n = n0; n <= n1; n++) {
			int wb = bb + sb * n;
			if (wb >> 4 != csb) {
				csb = wb >> 4;
				lo = base(wa >> 4, csb, c0 >> 4);
				if (two) hi = base(wa >> 4, csb, c1 >> 4);
			}
			int r = row(see, lo, wa & 15, wb & 15) >>> (c0 & 15);
			if (two) r |= row(see, hi, wa & 15, wb & 15) << 16 - (c0 & 15);
			r = ~r & mask;
			if (sc < 0) r = Integer.reverse(r) >>> 32 - width;
			rows[n - n0] = r;
			any |= r;
		}
		return any;
	}

	/** The blocks in `marks` are in sight. True when any of them is hidden from others. */
	private boolean mark(int n0, int n1, int m0, int m1) {
		int ia = (wa & 15) << ha, width = m1 - m0 + 1;
		int c0 = sc > 0 ? bc + m0 : bc - m1, c1 = c0 + width - 1;
		int csb = Integer.MIN_VALUE, lo = 0, hi = 0;
		boolean two = c0 >> 4 != c1 >> 4;
		long hit = 0;
		for (int n = n0; n <= n1; n++) {
			int wb = bb + sb * n;
			if (wb >> 4 != csb) {
				csb = wb >> 4;
				lo = base(wa >> 4, csb, c0 >> 4);
				if (two) hi = base(wa >> 4, csb, c1 >> 4);
			}
			int r = marks[n - n0];
			if (r == 0) continue;
			if (sc < 0) r = Integer.reverse(r) >>> 32 - width;
			int i = ia | (wb & 15) << hb;
			long bits = (long) r << (c0 & 15);
			hit |= put(lo, i, (int) bits & 0xFFFF);
			if (two) hit |= put(hi, i, (int) (bits >>> 16));
		}
		return hit != 0;
	}

	private long put(int base, int i, int bits) {
		int w = base + (i >> 6);
		if (hc == 0) {
			long s = (long) bits << i & hid[w];
			if (s != 0) seen[w] |= s;
			return s;
		}
		long any = 0;
		for (int j = 0; j < 4; j++) {
			long s = ((bits >>> (j << 2) & 15) * SPREAD & EVERY) << i & hid[w + j];
			if (s != 0) seen[w + j] |= s;
			any |= s;
		}
		return any;
	}

	// ---------------------------------------------------------------- round the corner

	private long[] grown = new long[0], next = new long[0];
	private int[] active = new int[256];
	private int activeCount;
	private boolean[] isActive = new boolean[256];

	/** Where the bits of the section next to this one start (d: 0 east, 1 west, 2 south, 3 north, 4 up, 5 down). */
	private int beside(int n, int d) {
		long k = keys[n];
		return at(Keys.sx(k) + (d == 0 ? 1 : d == 1 ? -1 : 0), Keys.sy(k) + (d == 4 ? 1 : d == 5 ? -1 : 0), Keys.sz(k) + (d == 2 ? 1 : d == 3 ? -1 : 0));
	}

	private void room() {
		int n = see.length;
		if (grown.length < n) grown = Arrays.copyOf(grown, n);
		if (next.length < n) next = Arrays.copyOf(next, n);
		if (isActive.length < n / 64) isActive = Arrays.copyOf(isActive, n / 64);
	}

	private void activate(int n) {
		if (isActive[n]) return;
		isActive[n] = true;
		if (activeCount == active.length) active = Arrays.copyOf(active, activeCount * 2);
		active[activeCount++] = n;
		Arrays.fill(grown, n * 64, n * 64 + 64, 0);
		Arrays.fill(next, n * 64, n * 64 + 64, 0);
	}

	/**
	 * The margin: hidden air up to `steps` blocks on from air in sight (within `radius` of the eye) counts as in sight too,
	 * and so do the blocks around all of that.
	 */
	void margin(int steps, double radius) {
		activeCount = 0;
		double r2 = radius * radius;
		int had = count;
		for (int n = FIRST; n < had; n++) {
			long key = keys[n];
			double x0 = (Keys.sx(key) << 4) - eyeX, y0 = (Keys.sy(key) << 4) - eyeY, z0 = (Keys.sz(key) << 4) - eyeZ;
			double dx = Math.max(0, Math.max(x0, -x0 - 16)), dy = Math.max(0, Math.max(y0, -y0 - 16)), dz = Math.max(0, Math.max(z0, -z0 - 16));
			if (dx * dx + dy * dy + dz * dz > r2) continue;
			int b = n * 64;
			long any = 0;
			for (int w = 0; w < 64; w++) any |= seen[b + w] & see[b + w];
			if (any == 0) continue;
			room();
			activate(n);
			double fx = Math.max(Math.abs(x0), Math.abs(x0 + 16)), fy = Math.max(Math.abs(y0), Math.abs(y0 + 16)), fz = Math.max(Math.abs(z0), Math.abs(z0 + 16));
			if (fx * fx + fy * fy + fz * fz <= r2) {
				for (int w = 0; w < 64; w++) grown[b + w] = seen[b + w] & see[b + w];
				continue;
			}
			for (int w = 0; w < 64; w++) {
				long v = seen[b + w] & see[b + w];
				if (v == 0) continue;
				double py = y0 + (w >> 2) + 0.5;
				for (int j = 0; j < 4; j++) {
					if ((v >>> (j << 4) & 0xFFFF) == 0) continue;
					double pz = z0 + ((w & 3) << 2 | j) + 0.5, left = r2 - py * py - pz * pz;
					long row = 0;
					if (left >= 0) {
						double half = Math.sqrt(left);
						// block i counts when |x0 + i + 0.5| <= half
						int lo = Math.max(0, (int) Math.ceil(-half - x0 - 0.5)), hi = Math.min(15, (int) Math.floor(half - x0 - 0.5));
						if (lo <= hi) row = (1L << hi + 1) - (1L << lo);
					}
					v &= ~(0xFFFFL << (j << 4)) | row << (j << 4);
				}
				grown[b + w] = v;
			}
		}
		if (activeCount == 0) return;
		for (int step = 0; step <= steps; step++) {
			int now = activeCount;
			for (int i = 0; i < now; i++) spread(active[i]);
			boolean walls = step == steps;
			for (int i = 0; i < activeCount; i++) {
				int b = active[i] * 64;
				if (walls) {
					for (int w = b; w < b + 64; w++) seen[w] |= grown[w] | next[w] & hid[w] & ~see[w];
				} else {
					for (int w = b; w < b + 64; w++) {
						grown[w] |= next[w] & hid[w] & see[w];
						next[w] = 0;
					}
				}
			}
		}
		for (int i = 0; i < activeCount; i++) isActive[active[i]] = false;
	}

	private static final long X0 = 0x0001_0001_0001_0001L, X15 = 0x8000_8000_8000_8000L;

	/** next |= grown and every block next to it (in the sections around too). */
	private void spread(int n) {
		int b = n * 64;
		long all = 0, up = 0, down = 0, south = 0, north = 0;
		long[] g = grown, out = next;
		for (int w = 0; w < 64; w++) {
			long v = g[b + w];
			if (v == 0) continue;
			all |= v;
			out[b + w] |= v | (v << 1) & ~X0 | (v >>> 1) & ~X15 | v << 16 | v >>> 16;
			if ((w & 3) != 0) out[b + w - 1] |= v << 48;
			else north |= v & 0xFFFF;
			if ((w & 3) != 3) out[b + w + 1] |= v >>> 48;
			else south |= v >>> 48;
			if (w >= 4) out[b + w - 4] |= v;
			else down |= v;
			if (w < 60) out[b + w + 4] |= v;
			else up |= v;
		}
		if (all == 0) return;
		if ((all & X15) != 0) {
			int o = side(n, 0);
			for (int w = 0; w < 64; w++) next[o + w] |= (grown[b + w] & X15) >>> 15;
		}
		if ((all & X0) != 0) {
			int o = side(n, 1);
			for (int w = 0; w < 64; w++) next[o + w] |= (grown[b + w] & X0) << 15;
		}
		if (south != 0) {
			int o = side(n, 2);
			for (int w = 3; w < 64; w += 4) next[o + w - 3] |= grown[b + w] >>> 48;
		}
		if (north != 0) {
			int o = side(n, 3);
			for (int w = 0; w < 64; w += 4) next[o + w + 3] |= grown[b + w] << 48;
		}
		if (up != 0) {
			int o = side(n, 4);
			for (int w = 0; w < 4; w++) next[o + w] |= grown[b + 60 + w];
		}
		if (down != 0) {
			int o = side(n, 5);
			for (int w = 0; w < 4; w++) next[o + 60 + w] |= grown[b + w];
		}
	}

	/** The section next to this one, with room to spread into. */
	private int side(int n, int d) {
		int o = beside(n, d);
		if (o < FIRST * 64) return 0; // above or below the world: a scratch section nobody reads
		room();
		activate(o >> 6);
		return o;
	}

	// ---------------------------------------------------------------- patches

	private final it.unimi.dsi.fastutil.longs.LongOpenHashSet cubes = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
	private final long[] cubeOpen = new long[34 * 34], cubeAir = new long[34 * 34], cubeOut = new long[34 * 34];
	/** What the player has already, per loaded section (null = nothing). */
	long[][] had = new long[256][];

	/**
	 * Caves load in patches (a grid of cubes of g blocks): where new air is in sight, the rest of that same air inside the
	 * cube goes with it, and the blocks around it. Only air joined to it: a cave behind rock stays hidden.
	 */
	void patches(int g) {
		cubes.clear();
		int n1 = count;
		for (int n = FIRST; n < n1; n++) {
			int b = n * 64;
			long[] h = had[n];
			long key = keys[n];
			int x0 = Keys.sx(key) << 4, y0 = Keys.sy(key) << 4, z0 = Keys.sz(key) << 4;
			for (int w = 0; w < 64; w++) {
				long v = seen[b + w] & see[b + w] & (h == null ? -1L : ~h[w]);
				if (v == 0) continue;
				int cy = Math.floorDiv(y0 + (w >> 2), g);
				for (int j = 0; j < 4; j++) {
					int row = (int) (v >>> (j << 4)) & 0xFFFF;
					if (row == 0) continue;
					int cz = Math.floorDiv(z0 + ((w & 3) << 2 | j), g);
					while (row != 0) {
						int x = x0 + Integer.numberOfTrailingZeros(row), cx = Math.floorDiv(x, g), end = (cx + 1) * g - x0;
						cubes.add(Keys.pos(cx, cy, cz));
						if (end >= 16) break;
						row &= -1 << end;
					}
				}
			}
		}
		var it = cubes.iterator();
		while (it.hasNext()) {
			long c = it.nextLong();
			cube(Keys.x(c) * g, Keys.y(c) * g, Keys.z(c) * g, g);
		}
	}

	private void cube(int x0, int y0, int z0, int g) {
		final int size = g + 2, bx = x0 - 1, by = y0 - 1, bz = z0 - 1;
		final long[] open = cubeOpen, air = cubeAir, out = cubeOut;
		Arrays.fill(open, 0, size * size, 0);
		Arrays.fill(air, 0, size * size, 0);
		// Its blocks as rows along x (bit 0 is the block just outside it).
		for (int sx = bx >> 4; sx <= bx + size - 1 >> 4; sx++) {
			int shift = (sx << 4) - bx;
			for (int sz = bz >> 4; sz <= bz + size - 1 >> 4; sz++) {
				for (int sy = by >> 4; sy <= by + size - 1 >> 4; sy++) {
					int b = at(sx, sy, sz);
					long[] h = had[b >> 6];
					for (int y = Math.max(by, sy << 4), y1 = Math.min(by + size, (sy << 4) + 16); y < y1; y++) {
						for (int z = Math.max(bz, sz << 4), z1 = Math.min(bz + size, (sz << 4) + 16); z < z1; z++) {
							int w = (y & 15) << 2 | (z & 15) >> 2, by16 = (z & 3) << 4, r = (y - by) * size + z - bz;
							long o = see[b + w] >>> by16 & 0xFFFF, s = o & (seen[b + w] & (h == null ? -1L : ~h[w])) >>> by16;
							open[r] |= shift >= 0 ? o << shift : o >>> -shift;
							air[r] |= shift >= 0 ? s << shift : s >>> -shift;
						}
					}
				}
			}
		}
		long in = (1L << g) - 1 << 1;
		for (int y = 0; y < size; y++) {
			for (int z = 0; z < size; z++) {
				int r = y * size + z;
				if (y == 0 || z == 0 || y == size - 1 || z == size - 1) air[r] = 0;
				else air[r] &= in;
			}
		}
		// Through its air, there and back until nothing's new.
		boolean more = true;
		while (more) {
			more = false;
			for (int y = 1; y <= g; y++) {
				for (int r = y * size + 1, e = r + g; r < e; r++) {
					long o = open[r] & in, v = air[r], n = (v | air[r - 1] | air[r - size]) & o;
					if (n == v) continue;
					n = fill(n, o);
					air[r] = n;
					more = true;
				}
			}
			if (!more) break;
			more = false;
			for (int y = g; y >= 1; y--) {
				for (int r = y * size + g, e = r - g; r > e; r--) {
					long o = open[r] & in, v = air[r], n = (v | air[r + 1] | air[r + size]) & o;
					if (n == v) continue;
					n = fill(n, o);
					air[r] = n;
					more = true;
				}
			}
		}
		// That air and the blocks around it.
		for (int y = 0; y < size; y++) {
			for (int z = 0; z < size; z++) {
				int r = y * size + z;
				long v = air[r], a = v << 1 | v >>> 1;
				if (z > 0) a |= air[r - 1];
				if (z < size - 1) a |= air[r + 1];
				if (y > 0) a |= air[r - size];
				if (y < size - 1) a |= air[r + size];
				out[r] = v | a & ~open[r];
			}
		}
		for (int sx = bx >> 4; sx <= bx + size - 1 >> 4; sx++) {
			int shift = (sx << 4) - bx;
			for (int sz = bz >> 4; sz <= bz + size - 1 >> 4; sz++) {
				for (int sy = by >> 4; sy <= by + size - 1 >> 4; sy++) {
					int b = at(sx, sy, sz);
					if (b < FIRST * 64) continue;
					for (int y = Math.max(by, sy << 4), y1 = Math.min(by + size, (sy << 4) + 16); y < y1; y++) {
						for (int z = Math.max(bz, sz << 4), z1 = Math.min(bz + size, (sz << 4) + 16); z < z1; z++) {
							long v = out[(y - by) * size + z - bz];
							v = (shift >= 0 ? v >>> shift : v << -shift) & 0xFFFF;
							if (v == 0) continue;
							int w = b + ((y & 15) << 2 | (z & 15) >> 2);
							seen[w] |= v << ((z & 3) << 4) & hid[w];
						}
					}
				}
			}
		}
	}

	/** The see-through blocks of this row joined to the ones in n. */
	private static long fill(long n, long open) {
		while (true) {
			long v = (n | n << 1 | n >>> 1) & open;
			if (v == n) return n;
			n = v;
		}
	}

	/** Where this section's bits start. */
	private int at(int sx, int sy, int sz) {
		int x = sx - gx0, y = sy - lowest, z = sz - gz0;
		if (y < 0 || y >= layers) return AIR;
		if (x < 0 || z < 0 || x >= gw || z >= gw) return 0;
		int g = (y * gw + z) * gw + x, s = grid[g];
		return s != 0 ? s : load(g);
	}

	/** This block is in their sight, whatever the lines say. */
	void mark(int x, int y, int z) {
		int b = at(x >> 4, y >> 4, z >> 4), i = Bits.index(x, y, z);
		if (b >= FIRST * 64) seen[b + (i >> 6)] |= 1L << i & hid[b + (i >> 6)];
	}

	/** Is anything hidden in sight? */
	boolean any() {
		for (int i = FIRST * 64, end = count * 64; i < end; i++) if (seen[i] != 0) return true;
		return false;
	}

	/** What's in sight of this loaded section that the player doesn't have yet. null when there's nothing. */
	long @Nullable [] fresh(int n) {
		long[] h = had[n], out = null;
		for (int w = 0, b = n * 64; w < 64; w++, b++) {
			long v = seen[b];
			if (v == 0 || h != null && (v &= ~h[w]) == 0) continue;
			if (out == null) out = new long[Bits.WORDS];
			out[w] = v;
		}
		return out;
	}

	/** Is this block marked as in sight? (For tests.) */
	boolean sees(int x, int y, int z) {
		int b = at(x >> 4, y >> 4, z >> 4), i = Bits.index(x, y, z);
		return b >= FIRST * 64 && (seen[b + (i >> 6)] & 1L << i) != 0;
	}
}
