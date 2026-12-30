package com.depository_manage.entity;

import lombok.Data;

@Data
public class BearingInventory {
    private int id; // 新增字段，用于存储唯一标识符
    private String boxText;
    private String boxNumber;
    private int quantityInStock;
    private int totalBoxes; // 新增字段，用于存储总箱数
    private int depositoryId; // 保持为 int 类型
    private int iter;
    private String operationType; // 新增字段，用于区分操作类型

    // 转出仍走独立的转仓流程。
    public static boolean requiresOutboundRecord(String operationType) {
        return "出库".equals(operationType) || "返库".equals(operationType);
    }
}
