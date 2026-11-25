package com.depository_manage.service.impl;

import com.depository_manage.entity.BearingInventory;
import com.depository_manage.entity.BearingRecord;
import com.depository_manage.exception.InventoryOperationException;
import com.depository_manage.mapper.BearingRecordMapper;
import com.depository_manage.service.BearingInventoryService;
import com.depository_manage.service.BearingRecordService;
import com.depository_manage.service.ProductIdService;
import com.depository_manage.utils.ObjectFormatUtil;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.persistence.EntityNotFoundException;
import javax.transaction.Transactional;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Map;

@Service
public class BearingRecordServiceImpl implements BearingRecordService {

    @Autowired
    private BearingRecordMapper bearingRecordMapper;
    @Autowired
    private BearingInventoryService bearingInventoryService;
    @Autowired
    private ProductIdService productIdService;
    @Override
    public void addBearingRecord(BearingRecord record) {
        bearingRecordMapper.insertBearingRecord(record);
    }

    @Override
    public void updateBearingRecord(BearingRecord updatedRecord) {
        BearingRecord originalRecord = bearingRecordMapper.selectBearingRecordById(updatedRecord.getId());
        bearingRecordMapper.updateBearingRecord(updatedRecord);
        // 只有当记录实质上发生变化时，才需要调整库存
        if (!originalRecord.equals(updatedRecord)) {
            bearingInventoryService.adjustInventoryBasedOnUpdate(originalRecord, updatedRecord);
        }
    }

    @Override
    @Transactional
    public void deleteBearingRecordById(int id) {
        BearingRecord record = bearingRecordMapper.selectBearingRecordById(id);
        if (record == null) {
            throw new EntityNotFoundException("这条记录已不存在。");
        }

        String boxText = record.getBoxText();
        String boxNumber = record.getBoxNumber();
        int iter = record.getIter();
        if (boxText == null || boxText.trim().isEmpty()
                || boxNumber == null || boxNumber.trim().isEmpty() || iter <= 0) {
            throw new InventoryOperationException("箱号、编号或轮次缺失，无法确认要撤销的箱子。");
        }
        String depository = getLocalStockDepository(record);
        int depositoryId = "SAB".equals(depository) ? 1 : 2;
        // 出入库和撤销先锁同一条库存，再读取箱号状态和流水。
        BearingInventory inventory = bearingInventoryService.getBearingInventoryForUpdate(boxText, depositoryId);
        if (inventory == null) {
            throw new InventoryOperationException("找不到该仓库的库存记录，无法撤销。");
        }

        String alternateBoxText = boxText.startsWith("Z") ? boxText.substring(1) : "Z" + boxText;
        List<BearingRecord> history = bearingRecordMapper.selectStockHistoryForUpdate(
                boxText, alternateBoxText, boxNumber, iter);
        if (history.isEmpty() || history.get(history.size() - 1).getId() != id) {
            throw new InventoryOperationException("只能撤销同一箱号、编号及轮次的最后一笔出入库流水。");
        }

        boolean inStock = false;
        for (BearingRecord entry : history) {
            if (!depository.equals(getLocalStockDepository(entry)) || !boxText.equals(entry.getBoxText())) {
                throw new InventoryOperationException("该箱有跨仓流水，请先核对转仓记录。");
            }
            boolean inbound = "入库".equals(entry.getTransactionType());
            if (entry.getTime() == null || inbound == inStock) {
                throw new InventoryOperationException("该箱的入库、出库或返库流水不完整或顺序异常，无法撤销。");
            }
            inStock = inbound;
        }

        BearingRecord latest = history.get(history.size() - 1);
        if (latest.getQuantity() <= 0) {
            throw new InventoryOperationException("流水数量无效，无法撤销。");
        }
        if (productIdService.hasStockedBoxInOtherDepository(boxText, alternateBoxText, boxNumber, depositoryId, iter)) {
            throw new InventoryOperationException("该箱在另一仓库有在库记录，请先核对转仓流水。");
        }
        int expectedStocked = inStock ? 1 : 0;
        if (productIdService.updateStockedStatusIfCurrent(
                boxText, boxNumber, depositoryId, iter, expectedStocked, 1 - expectedStocked) != 1) {
            throw new InventoryOperationException("找不到唯一的箱号编号，或 ID 表的在库状态与流水不一致。");
        }
        bearingInventoryService.adjustStockForDeletion(inventory, latest.getQuantity(), !inStock);
        if (bearingRecordMapper.deleteBearingRecordById(id) != 1) {
            throw new InventoryOperationException("删除流水失败，请刷新后再试。");
        }
    }

    private String getLocalStockDepository(BearingRecord record) {
        String transactionType = record.getTransactionType();
        if (!"入库".equals(transactionType) && !"出库".equals(transactionType) && !"返库".equals(transactionType)) {
            throw new InventoryOperationException("仅支持撤销同仓的入库、出库或返库，转仓流水请先人工核对。");
        }
        String depository = record.getDepository();
        String currentDepository = record.getCurrentDepository();
        if ((!"SAB".equals(depository) && !"ZAB".equals(depository))
                || (currentDepository != null && !currentDepository.trim().isEmpty()
                    && !depository.equals(currentDepository))) {
            throw new InventoryOperationException("流水的厂区与实际仓库不一致，无法撤销。");
        }
        return depository;
    }

    @Override
    public BearingRecord getBearingRecordById(int id) {
        return bearingRecordMapper.selectBearingRecordById(id);
    }
    @Override
    public int countBearingRecords(Map<String, Object> params) {
        return bearingRecordMapper.countBearingRecords(params);
    }
    @Override
    public List<BearingRecord> filterBearingRecords(Map<String, Object> params) {
        Integer sizee = 8, page = 1;
        if (params.containsKey("sizee")) {
            sizee = ObjectFormatUtil.toInteger(params.get("sizee"));
            params.put("sizee", sizee);
        }
        if (params.containsKey("page")) {
            page = ObjectFormatUtil.toInteger(params.get("page"));
            params.put("begin", (page - 1) * sizee);
        }
        return bearingRecordMapper.selectAllBearingRecords(params);
    }

    @Override
    public boolean hasSpecialRecord(String boxText, String boxNumber, String depository, int quantity, int iter) {
        return bearingRecordMapper.hasSpecialRecord(boxText, boxNumber, depository, quantity, iter);
    }


    @Override
    public List<BearingRecord> selectInventoryByCutoffDate(Map<String, Object> params) {
        Integer size = 8, page = 1;
        if (params.containsKey("size")) {
            size = ObjectFormatUtil.toInteger(params.get("size"));
            params.put("size", size);
        }
        if (params.containsKey("page")) {
            page = ObjectFormatUtil.toInteger(params.get("page"));
            params.put("begin", (page - 1) * size);
        }
        return bearingRecordMapper.selectInventoryByCutoffDate(params);
    }
    @Override
    public List<Map<String, Object>> getEveryPairData(String depository, String startDate, String endDate, String state) {
        return bearingRecordMapper.everyPair(depository, startDate, endDate, state);
    }

    @Override
    public List<Map<String, Object>> getEveryPairForModel(String startDate, String endDate, String state) {
        return bearingRecordMapper.everyPairForModel(startDate, endDate, state);
    }

    @Override
    public List<Map<String, Object>> condWarn( String startDate, String endDate, String state) {
        return bearingRecordMapper.condWarn(startDate, endDate, state);
    }

    @Override
    public List<Map<String, Object>> getInventoryStatus(Date cutoffDate, String depository, String state) {
        return bearingRecordMapper.selectInventoryStatus(cutoffDate, depository, state);
    }

    @Override
    public boolean hasTransferInRecord(String boxText, String boxNumber, int iter) {
        return bearingRecordMapper.findTransferInRecord(boxText, boxNumber, iter);
    }
    @Override
    public boolean checkForTransferOut(String boxText, String boxNumber, int iter) {
        // 调用mapper的方法来执行查询
        return bearingRecordMapper.findTransferOutRecord(boxText, boxNumber, iter);
    }

    @Override
    public List<Map<String, Object>> getComprehensiveTransferRecords(Map<String, Object> params) {
        return bearingRecordMapper.selectComprehensiveTransferRecords(params);
    }
    @Override
    public int getComprehensiveTransferRecordsCount() {
        return bearingRecordMapper.selectComprehensiveTransferRecordsCount();
    }

    @Override
    public Map<String, Object> getCountsByDateAndDepository(Date date, String depository, Integer depositoryId) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd");
        String formattedDate = sdf.format(date);
        return bearingRecordMapper.selectCountsByDateAndDepository(formattedDate, depository, depositoryId);
    }
    @Override
    public String getCurrentState(String boxText, String boxNumber) {
        return bearingRecordMapper.getCurrentState(boxText, boxNumber);
    }
    @Override
    public BearingRecord findRecordWithNoOutstockAfterRestock(String boxText) {
        return bearingRecordMapper.findRecordWithNoOutstockAfterRestock(boxText);
    }

    @Override
    public List<BearingRecord> findReusableRecords(String boxText, String boxType, int depositoryId) {
        String depository = depositoryId == 1 ? "SAB" : "ZAB";
        return bearingRecordMapper.findReusableRecords(boxText, boxType, depositoryId, depository);
    }

    @Override
    public BearingRecord selectBearingRecordsByBoxTextAndDepositoryId(String boxText, int depositoryId) {
        return bearingRecordMapper.selectBearingRecordsByBoxTextAndDepositoryId(boxText, depositoryId);
    }
    @Override
    public List<Map<String, Object>> getMonthlyInventory(String customer,String depository, String state, String year) {
        return bearingRecordMapper.selectMonthlyInventory(customer,depository, state, year);
    }
    @Override
    public List<Map<String, Object>> getDayInventory(String depository, String state, String startOfMonth, String startOfNextMonth) {
        return bearingRecordMapper.selectDayInventory(depository, state, startOfMonth, startOfNextMonth);
    }
}
