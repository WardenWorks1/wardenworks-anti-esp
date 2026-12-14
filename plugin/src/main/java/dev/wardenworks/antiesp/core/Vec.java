package dev.wardenworks.antiesp.core;

/** A point or direction. */
public final class Vec {
	public final double x, y, z;

	public Vec(double x, double y, double z) {
		this.x = x;
		this.y = y;
		this.z = z;
	}

	public double distanceToSqr(double ox, double oy, double oz) {
		double dx = x - ox, dy = y - oy, dz = z - oz;
		return dx * dx + dy * dy + dz * dz;
	}
}
