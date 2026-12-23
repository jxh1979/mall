package com.complex.platform.floorplan;

/** 第 586 条 586-R1：平面图所在综合体可对应的一间铺位；onPlan＝这间已经画在本图上，不能再对应。 */
public record FloorPlanSpaceOption(String id, String spaceName, String floorNo, boolean onPlan) {
}
