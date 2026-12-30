package com.depository_manage.service;

import com.depository_manage.entity.Bearing;
import com.depository_manage.entity.BearingInventory;
import com.depository_manage.entity.BearingRecord;
import com.depository_manage.exception.InventoryOperationException;
import com.depository_manage.mapper.BearingRecordMapper;
import org.springframework.stereotype.Service;

import java.util.Date;

/**
 * Builds a complete bearing_records row from an operation request and the
 * matching bearing master data.
 */
@Service
public class BearingRecordWriterService {

    private final BearingRecordMapper bearingRecordMapper;
    private final BearingService bearingService;

    public BearingRecordWriterService(BearingRecordMapper bearingRecordMapper,
                                      BearingService bearingService) {
        this.bearingRecordMapper = bearingRecordMapper;
        this.bearingService = bearingService;
    }

    /**
     * Enriches and inserts one operation record.  Throwing here is intentional:
     * callers in a transaction must not commit an inventory change without this
     * audit row.
     */
    public void createAndInsert(BearingRecord record) {
        createAndInsert(record, false);
    }

    void createAndInsert(BearingRecord record, boolean forPC) {
        String adjustedBoxText = record.getBoxText();
        String currentDepository = record.getDepository();
        boolean outboundAfterTransfer = "出库".equals(record.getTransactionType())
                && bearingRecordMapper.findTransferInRecord(record.getBoxText(), record.getBoxNumber(), record.getIter());
        // 两端返库原来都使用 /bearingRecords，按箱号前缀转换，无需转入历史，也不交换 PC 厂区。
        if ("转入".equals(record.getTransactionType()) || "返库".equals(record.getTransactionType()) || outboundAfterTransfer) {
            boolean isFromZabToSab = "SAB".equals(currentDepository) && adjustedBoxText.startsWith("Z");
            boolean isFromSabToZab = "ZAB".equals(currentDepository) && !adjustedBoxText.startsWith("Z");
            if (isFromZabToSab) {
                adjustedBoxText = adjustedBoxText.substring(1);
                currentDepository = "ZAB";
            } else if (isFromSabToZab) {
                adjustedBoxText = "Z" + adjustedBoxText;
                currentDepository = "SAB";
            }
        }

        String currentState = bearingRecordMapper.getCurrentState(record.getBoxText(), record.getBoxNumber());
        if (currentState == null) {
            currentState = "正常";
        }

        Bearing bearing = bearingService.getBearingByBoxTextAndDepository(
                adjustedBoxText, record.getDepository());
        if (bearing == null) {
            throw new InventoryOperationException("未找到对应轴承基础资料，" + record.getTransactionType() + "事务已回滚");
        }

        record.setCustomer(bearing.getCustomer());
        record.setModel(bearing.getModel());
        record.setProductCategory(bearing.getProductCategory());
        record.setSteelType(bearing.getSteelType());
        record.setSteelGrade(bearing.getSteelGrade());
        // 保留 /bearingRecords/OutPC 对转入后再出库的厂区标记，实际仓库仍写 current_depository。
        String depository = bearing.getDepository();
        if (forPC && outboundAfterTransfer) {
            depository = "SAB".equals(depository) ? "ZAB" : "SAB";
        }
        record.setDepository(depository);
        record.setStorageLocation(bearing.getStorageLocation());
        record.setOuterInnerRing(bearing.getOuterInnerRing());
        record.setSize(bearing.getSize());
        // bearing_records.pair is a primitive int while the master-data field
        // is nullable.  A missing pair must not abort a completed stock-in.
        record.setPair(bearing.getPair() == null ? 0 : bearing.getPair());
        record.setState(currentState);
        record.setCurrentDepository(currentDepository);
        record.setSingleEight(bearing.getSingleEight());
        record.setMode(bearing.getMode());
        record.setTime(new Date());

        int inserted = bearingRecordMapper.insertBearingRecord(record);
        if (BearingInventory.requiresOutboundRecord(record.getTransactionType()) && inserted != 1) {
            throw new InventoryOperationException(record.getTransactionType() + "记录写入失败，事务已回滚");
        }
    }
}
