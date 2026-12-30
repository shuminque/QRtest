package com.depository_manage.service.impl;

import com.depository_manage.entity.BearingInventory;
import com.depository_manage.entity.BearingRecord;
import com.depository_manage.entity.InventoryInfo;
import com.depository_manage.entity.ProductId;
import com.depository_manage.exception.InventoryOperationException;
import com.depository_manage.exception.OperationAlreadyDoneException;
import com.depository_manage.mapper.BearingInventoryMapper;
import com.depository_manage.service.BearingInventoryService;
import com.depository_manage.service.BearingRecordService;
import com.depository_manage.service.ProductIdService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.Objects;

@Service
public class BearingInventoryServiceImpl implements BearingInventoryService {
    private static final Logger log = LoggerFactory.getLogger(BearingInventoryServiceImpl.class);

    @Autowired
    private BearingInventoryMapper bearingInventoryMapper;

    @Autowired
    private ProductIdService productIdService; // 注入ProductIdService
    @Autowired
    private BearingRecordService bearingRecordService; // 注入ProductIdService
    @Override
    public void addBearingInventory(BearingInventory bearingInventory) {
        bearingInventoryMapper.insertBearingInventory(bearingInventory);
    }

    @Override
    public BearingInventory getBearingInventory(String boxText) {
        return bearingInventoryMapper.selectBearingInventory(boxText);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void stockIn(BearingInventory inventory) {
        log.info("stockIn start, boxText={}, boxNumber={}, iter={}, depositoryId={}, operationType={}",
                inventory.getBoxText(), inventory.getBoxNumber(), inventory.getIter(),
                inventory.getDepositoryId(), inventory.getOperationType());
        try {
            boolean isTransferIn = "转入".equals(inventory.getOperationType());
            // depositoryId 表示当前登录账号实际操作的仓库，而不是二维码生成时写入的仓库。
            // 二维码是不可变凭证；跨仓时仅转换箱号显示，库存必须落在当前操作仓。
            int targetDepositoryId = inventory.getDepositoryId();
            BearingInventory existingInventory = bearingInventoryMapper.selectBearingInventoryForUpdate(
                    inventory.getBoxText(), targetDepositoryId);

            boolean isStocked = productIdService.isProductStocked(
                    inventory.getBoxText(), inventory.getBoxNumber(), targetDepositoryId, inventory.getIter()
            );
            if (isStocked) {
                throw new OperationAlreadyDoneException("产品已入库，不能再次入库");
            }
            if (existingInventory != null) {
                int newQuantity = existingInventory.getQuantityInStock() + inventory.getQuantityInStock();
                existingInventory.setQuantityInStock(newQuantity);
                existingInventory.setTotalBoxes(existingInventory.getTotalBoxes() + 1);
                bearingInventoryMapper.updateBearingInventory(existingInventory);
            } else {
                inventory.setTotalBoxes(1);
                bearingInventoryMapper.insertBearingInventory(inventory);
            }
            ProductId existingInTarget = productIdService.findProductId(
                    inventory.getBoxText(), inventory.getBoxNumber(),
                    targetDepositoryId, inventory.getIter());
            if (!isTransferIn || existingInTarget != null) {
                // 普通入库：目标仓库必须已有记录（生成二维码时创建），UPDATE 0 行视为数据异常
                // 转入且目标仓库已有残留记录：UPDATE 置为已入库
                int stockedRows = productIdService.updateStockedStatus(
                        inventory.getBoxText(), inventory.getBoxNumber(),
                        inventory.getDepositoryId(), 1, inventory.getIter()
                );
                if (stockedRows <= 0) {
                    throw new InventoryOperationException("更新入库状态失败，事务将回滚");
                }
            }
            // 转入且目标仓库尚无记录（转入首例的常规情况）：跳过 UPDATE，
            // 由下方转入分支 saveOrUpdateBoxNumber 在目标仓库新建记录
            if ("转入".equals(inventory.getOperationType())) {
                ProductId newProductId = new ProductId();
                newProductId.setBoxText(inventory.getBoxText());
                newProductId.setBoxNumber(inventory.getBoxNumber());
                newProductId.setQuantity(inventory.getQuantityInStock());
                newProductId.setDepositoryId(targetDepositoryId);
                newProductId.setIsStocked(1);
                newProductId.setIter(inventory.getIter());
                newProductId.setCreationTime(new java.util.Date());
                ProductId savedProductId = productIdService.saveOrUpdateBoxNumber(newProductId);
                if (savedProductId == null) {
                    throw new InventoryOperationException("保存转入箱号失败，事务将回滚");
                }
            }
        } catch (OperationAlreadyDoneException e) {
            throw e;
        } catch (Exception e) {
            log.error("stockIn failed, boxText={}, boxNumber={}, iter={}, depositoryId={}, operationType={}",
                    inventory.getBoxText(), inventory.getBoxNumber(), inventory.getIter(),
                    inventory.getDepositoryId(), inventory.getOperationType(), e);
            throw new InventoryOperationException("入库失败，事务已回滚", e);
        }
    }
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void tranIn(BearingInventory inventory) throws OperationAlreadyDoneException, IllegalStateException {
        String adjustedBoxText = adjustBoxText(inventory.getBoxText());
        // 确定目标仓库ID
        int targetDepositoryId = inventory.getDepositoryId() == 1 ? 2 : 1;
        if ("转入".equals(inventory.getOperationType())) {
            inventory.setDepositoryId(targetDepositoryId);
        }
        BearingInventory existingInventory = bearingInventoryMapper.selectBearingInventoryForUpdate(
                inventory.getBoxText(), inventory.getDepositoryId());
        // 检查是否已经入库
        boolean isStocked = productIdService.isProductStocked(
                inventory.getBoxText(), inventory.getBoxNumber(), targetDepositoryId, inventory.getIter()
        );
        if (isStocked) {
            throw new OperationAlreadyDoneException("产品已入库，不能再次入库");
        }
        // 检查是否存在对应的转出记录
        boolean hasTransferOut = bearingRecordService.checkForTransferOut(
                adjustedBoxText,
                inventory.getBoxNumber(),
                inventory.getIter());
        if (!hasTransferOut) {
            throw new IllegalStateException("没有找到对应的转出记录，无法进行转入操作");
        }

        // 更新库存信息
        if (existingInventory != null) {
            int newQuantity = existingInventory.getQuantityInStock() + inventory.getQuantityInStock();
            existingInventory.setQuantityInStock(newQuantity);
            // 假设总箱数字段叫做 totalBoxes
            existingInventory.setTotalBoxes(existingInventory.getTotalBoxes() + 1); // 增加总箱数
            bearingInventoryMapper.updateBearingInventory(existingInventory);
        } else {
            // 第一次入库时，总箱数设置为 1
            inventory.setTotalBoxes(1);
            bearingInventoryMapper.insertBearingInventory(inventory);
        }
        // 更新状态为已入库
        System.out.println(inventory);
        productIdService.updateStockedStatus(
                inventory.getBoxText(), inventory.getBoxNumber(),
                inventory.getDepositoryId(),  1, inventory.getIter()
        );
        if ("转入".equals(inventory.getOperationType())) {
            ProductId existingProductId = productIdService.findProductId(
                    inventory.getBoxText(),
                    inventory.getBoxNumber(),
                    targetDepositoryId,
                    inventory.getIter()
            );
            if (existingProductId == null) {
                // 如果没有找到现有记录，创建新的 ProductId 记录
                ProductId newProductId = new ProductId();
                newProductId.setBoxText(inventory.getBoxText());
                newProductId.setBoxNumber(inventory.getBoxNumber());
                newProductId.setQuantity(inventory.getQuantityInStock());
                newProductId.setDepositoryId(targetDepositoryId);
                newProductId.setIsStocked(1);
                newProductId.setIter(inventory.getIter());
                productIdService.saveOrUpdateBoxNumber(newProductId);
            } else {
                // 如果找到了现有记录，更新状态为已入库
                existingProductId.setIsStocked(1);
                existingProductId.setQuantity(inventory.getQuantityInStock()); // 根据业务需求决定是否更新数量
                productIdService.saveOrUpdateBoxNumber(existingProductId);
            }
        }

    }
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void stockOut(BearingInventory inventory) {
        log.info("stockOut start, boxText={}, boxNumber={}, iter={}, depositoryId={}, operationType={}",
                inventory.getBoxText(), inventory.getBoxNumber(), inventory.getIter(),
                inventory.getDepositoryId(), inventory.getOperationType());
        try {
            // 出库仓由当前登录账号决定，不能通过二维码生成仓或历史转入记录反推。
            int adjustedDepositoryId = inventory.getDepositoryId();
            BearingInventory existingInventory = bearingInventoryMapper.selectBearingInventoryForUpdate(
                    inventory.getBoxText(), adjustedDepositoryId);
            boolean isStocked = productIdService.isProductStocked(
                    inventory.getBoxText(), inventory.getBoxNumber(), adjustedDepositoryId, inventory.getIter());
            if (!isStocked) {
                throw new OperationAlreadyDoneException("产品未入库，不能出库");
            }
            if (existingInventory != null && existingInventory.getQuantityInStock() >= inventory.getQuantityInStock()) {
                int newQuantity = existingInventory.getQuantityInStock() - inventory.getQuantityInStock();
                existingInventory.setQuantityInStock(newQuantity);
                existingInventory.setTotalBoxes(existingInventory.getTotalBoxes() - 1);
                saveOutboundInventory(existingInventory, inventory.getOperationType());
            } else {
                throw new IllegalStateException("库存不足或记录不存在，无法执行出库。");
            }
            int stockedRows = productIdService.updateStockedStatus(
                    inventory.getBoxText(), inventory.getBoxNumber(),
                    adjustedDepositoryId, 0, inventory.getIter());
            if (stockedRows <= 0) {
                throw new InventoryOperationException("更新出库状态失败，事务将回滚");
            }
        } catch (OperationAlreadyDoneException | IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.error("stockOut failed, boxText={}, boxNumber={}, iter={}, depositoryId={}, operationType={}",
                    inventory.getBoxText(), inventory.getBoxNumber(), inventory.getIter(),
                    inventory.getDepositoryId(), inventory.getOperationType(), e);
            throw new InventoryOperationException("出库失败，事务已回滚", e);
        }
    }
    private String adjustBoxText(String boxText) {
        if (boxText.startsWith("Z")) {
            // 如果boxText以Z开头，去掉Z
            return boxText.substring(1);
        } else {
            // 如果boxText不以Z开头，加上Z
            return "Z" + boxText;
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void stockOutForPC(BearingInventory inventory) {
        log.info("stockOutForPC start, boxText={}, boxNumber={}, iter={}, depositoryId={}, operationType={}",
                inventory.getBoxText(), inventory.getBoxNumber(), inventory.getIter(),
                inventory.getDepositoryId(), inventory.getOperationType());
        try {
            int adjustedDepositoryId = inventory.getDepositoryId();
            BearingInventory existingInventory = bearingInventoryMapper.selectBearingInventoryForUpdate(
                    inventory.getBoxText(), adjustedDepositoryId);
            boolean isStocked = productIdService.isProductStocked(
                    inventory.getBoxText(), inventory.getBoxNumber(), adjustedDepositoryId, inventory.getIter());
            if (!isStocked) {
                throw new OperationAlreadyDoneException("产品未入库，不能出库");
            }
            if (existingInventory != null && existingInventory.getQuantityInStock() >= inventory.getQuantityInStock()) {
                int newQuantity = existingInventory.getQuantityInStock() - inventory.getQuantityInStock();
                existingInventory.setQuantityInStock(newQuantity);
                existingInventory.setTotalBoxes(existingInventory.getTotalBoxes() - 1);
                saveOutboundInventory(existingInventory, inventory.getOperationType());
            } else {
                throw new IllegalStateException("库存不足或记录不存在，无法执行出库。");
            }
            int stockedRows = productIdService.updateStockedStatus(
                    inventory.getBoxText(), inventory.getBoxNumber(),
                    adjustedDepositoryId, 0, inventory.getIter()
            );
            if (stockedRows <= 0) {
                throw new InventoryOperationException("更新出库状态失败，事务将回滚");
            }
        } catch (OperationAlreadyDoneException | IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.error("stockOutForPC failed, boxText={}, boxNumber={}, iter={}, depositoryId={}, operationType={}",
                    inventory.getBoxText(), inventory.getBoxNumber(), inventory.getIter(),
                    inventory.getDepositoryId(), inventory.getOperationType(), e);
            throw new InventoryOperationException("PC出库失败，事务已回滚", e);
        }
    }

    private void saveOutboundInventory(BearingInventory inventory, String operationType) {
        int updated = bearingInventoryMapper.updateBearingInventory(inventory);
        if (BearingInventory.requiresOutboundRecord(operationType) && updated != 1) {
            throw new InventoryOperationException(operationType + "库存更新失败，事务已回滚");
        }
    }

    @Override
    public InventoryInfo getInventoryInfo(String boxText, String boxNumber, int depositoryId) {
        return bearingInventoryMapper.selectInventoryInfo(boxText, boxNumber, depositoryId);
    }
    @Override
    public BearingInventory getBearingInventoryForUpdate(String boxText, int depositoryId) {
        return bearingInventoryMapper.selectBearingInventoryForUpdate(boxText, depositoryId);
    }

    @Override
    public void adjustStockForDeletion(BearingInventory inventory, int quantity, boolean restoreStock) {
        int direction = restoreStock ? 1 : -1;
        long newQuantity = inventory.getQuantityInStock() + (long) direction * quantity;
        long newTotalBoxes = inventory.getTotalBoxes() + (long) direction;
        if (inventory.getQuantityInStock() < 0 || inventory.getTotalBoxes() < 0
                || newQuantity < 0 || newQuantity > Integer.MAX_VALUE
                || newTotalBoxes < 0 || newTotalBoxes > Integer.MAX_VALUE) {
            throw new InventoryOperationException("撤销后库存数量或箱数无效，请先核对库存。");
        }
        inventory.setQuantityInStock((int) newQuantity);
        inventory.setTotalBoxes((int) newTotalBoxes);
        if (bearingInventoryMapper.updateBearingInventory(inventory) != 1) {
            throw new InventoryOperationException("库存更新失败，请先核对该仓库的库存记录。");
        }
    }
    @Override
    public void adjustInventoryBasedOnUpdate(BearingRecord originalRecord, BearingRecord updatedRecord) {
        Integer originalDepositoryId = getDepositoryIdFromString(originalRecord.getCurrentDepository());
        Integer updatedDepositoryId = getDepositoryIdFromString(updatedRecord.getCurrentDepository());

        if (!Objects.equals(originalDepositoryId, updatedDepositoryId)) {
            // 根据业务需求处理仓库ID不一致的情况
        }

        int quantityChange = updatedRecord.getQuantity() - originalRecord.getQuantity();
        BearingInventory inventory = bearingInventoryMapper.selectBearingInventoryByBoxTextAndDepositoryId(
                updatedRecord.getBoxText(), updatedDepositoryId);
        if (inventory != null) {
            // 根据交易类型和数量变化调整库存
            if (Arrays.asList("入库", "转入").contains(updatedRecord.getTransactionType())) {
                inventory.setQuantityInStock(inventory.getQuantityInStock() + quantityChange);
            } else if (Arrays.asList("出库", "转出", "返库").contains(updatedRecord.getTransactionType())) {
                inventory.setQuantityInStock(inventory.getQuantityInStock() - quantityChange);
            }
            // 更新库存记录
            bearingInventoryMapper.updateBearingInventory(inventory);
        } else {
            // 如果没有找到库存记录，可能需要插入新的库存记录或进行其他处理
        }

        // 根据业务逻辑进一步处理，例如更新 product_ids 表的状态
    }
    private int getDepositoryIdFromString(String depository) {
        switch (depository) {
            case "SAB":
                return 1;
            case "ZAB":
                return 2;
            default:
                return 0; // 或者抛出一个异常，如果没有找到匹配的仓库
        }
    }
}
