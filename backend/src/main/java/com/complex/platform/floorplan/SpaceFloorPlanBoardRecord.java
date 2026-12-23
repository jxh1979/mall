package com.complex.platform.floorplan;

import java.util.List;

/** 第 586 条 586-R2：铺位看板用的一张平面图与图上对应到铺位的区域；状态、颜色、到期天数不在这里，由看板数据按铺位编号对。 */
public record SpaceFloorPlanBoardRecord(
        String floorPlanId,
        String projectId,
        String buildingCode,
        String floorNo,
        String planName,
        String imageUrl,
        Integer imageWidth,
        Integer imageHeight,
        List<Shape> shapes
) {
    public record Shape(String spaceId, List<FloorPlanPoint> polygonPoints) {
    }
}
