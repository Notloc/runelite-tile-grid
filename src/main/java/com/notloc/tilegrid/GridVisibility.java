package com.notloc.tilegrid;

public enum GridVisibility
{
	ALL("All"),
	WALKABLE("Walkable"),
	REACHABLE("Reachable");

	private final String name;

	GridVisibility(String name)
	{
		this.name = name;
	}

	@Override
	public String toString()
	{
		return name;
	}
}