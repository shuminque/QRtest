package com.depository_manage.controller;

import com.depository_manage.entity.BearingInventory;
import com.depository_manage.entity.InventoryInfo;
import com.depository_manage.exception.InventoryOperationException;
import com.depository_manage.exception.OperationAlreadyDoneException;
import com.depository_manage.security.bean.UserToken;
import com.depository_manage.service.BearingInventoryService;
import com.depository_manage.service.InventoryOperationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

@RestController
@RequestMapping("/bearingInventory")
public class BearingInventoryController {

    @Autowired
    private BearingInventoryService bearingInventoryService;
    @Autowired
    private InventoryOperationService inventoryOperationService;

    // API端点，例如获取库存、更新库存等
    @PostMapping("/add")
    public ResponseEntity<?> addBearingInventory(@RequestBody BearingInventory bearingInventory) {
        bearingInventoryService.addBearingInventory(bearingInventory);
        return ResponseEntity.ok().build();
    }
    @GetMapping("/{boxText}")
    public ResponseEntity<BearingInventory> getBearingInventory(@PathVariable String boxText) {
        BearingInventory bearingInventory = bearingInventoryService.getBearingInventory(boxText);
        if (bearingInventory != null) {
            return ResponseEntity.ok(bearingInventory);
        } else {
            return ResponseEntity.notFound().build();
        }
    }
    @PostMapping("/stockIn")
    public ResponseEntity<?> stockIn(@RequestBody BearingInventory inventory, HttpServletRequest request) {
        ResponseEntity<?> depositoryValidation = bindLoggedInDepository(inventory, request);
        if (depositoryValidation != null) {
            return depositoryValidation;
        }
        try {
            bearingInventoryService.stockIn(inventory);
            return ResponseEntity.ok(Collections.singletonMap("message", "Stock-in successful"));
        } catch (OperationAlreadyDoneException e) {
            // 返回一个错误响应
            return ResponseEntity
                    .status(HttpStatus.CONFLICT)
                    .body(Collections.singletonMap("message", e.getMessage()));
        } catch (InventoryOperationException e) {
            Map<String, Object> body = new HashMap<>();
            body.put("message", e.getMessage());
            body.put("transactionRolledBack", true);
            return ResponseEntity
                    .status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(body);
        }
    }
    /**
     * The scanner uses this endpoint so that inventory, product_ids and the
     * operation record are committed as one unit.
     */
    @PostMapping("/stockInWithRecord")
    public ResponseEntity<?> stockInWithRecord(@RequestBody BearingInventory inventory, HttpServletRequest request) {
        ResponseEntity<?> depositoryValidation = bindLoggedInDepository(inventory, request);
        if (depositoryValidation != null) {
            return depositoryValidation;
        }
        if (!"入库".equals(inventory.getOperationType())) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Collections.singletonMap("message", "该接口仅支持普通入库操作"));
        }
        try {
            inventoryOperationService.stockInAndCreateRecord(inventory);
            return ResponseEntity.ok(Collections.singletonMap("message", "Stock-in successful"));
        } catch (OperationAlreadyDoneException e) {
            return ResponseEntity
                    .status(HttpStatus.CONFLICT)
                    .body(Collections.singletonMap("message", e.getMessage()));
        } catch (InventoryOperationException e) {
            Map<String, Object> body = new HashMap<>();
            body.put("message", e.getMessage());
            body.put("transactionRolledBack", true);
            return ResponseEntity
                    .status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(body);
        }
    }
    @PostMapping("/stockTransferIn")
    public ResponseEntity<?> stockTransferIn(@RequestBody BearingInventory inventory) {
        try {
            bearingInventoryService.tranIn(inventory); // 注意这里调用的是tranIn方法
            return ResponseEntity.ok(Collections.singletonMap("message", "Transfer-in successful"));
        } catch (OperationAlreadyDoneException | IllegalStateException e) {
            // 返回一个错误响应
            return ResponseEntity
                    .status(HttpStatus.BAD_REQUEST)
                    .body(Collections.singletonMap("message", e.getMessage()));
        } catch (InventoryOperationException e) {
            Map<String, Object> body = new HashMap<>();
            body.put("message", e.getMessage());
            body.put("transactionRolledBack", true);
            return ResponseEntity
                    .status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(body);
        }
    }
    @PostMapping("/stockOutWithRecord")
    public ResponseEntity<?> stockOutWithRecord(@RequestBody BearingInventory inventory, HttpServletRequest request) {
        return completeStockOut(inventory, request, false, "出库");
    }

    @PostMapping("/stockOutForPCWithRecord")
    public ResponseEntity<?> stockOutForPCWithRecord(@RequestBody BearingInventory inventory, HttpServletRequest request) {
        return completeStockOut(inventory, request, true, "出库");
    }

    @PostMapping("/stockReturnWithRecord")
    public ResponseEntity<?> stockReturnWithRecord(@RequestBody BearingInventory inventory, HttpServletRequest request) {
        return completeStockOut(inventory, request, false, "返库");
    }

    @PostMapping("/stockReturnForPCWithRecord")
    public ResponseEntity<?> stockReturnForPCWithRecord(@RequestBody BearingInventory inventory, HttpServletRequest request) {
        return completeStockOut(inventory, request, true, "返库");
    }

    private ResponseEntity<?> completeStockOut(BearingInventory inventory, HttpServletRequest request,
                                               boolean forPC, String expectedOperation) {
        int qrDepositoryId = inventory.getDepositoryId();
        ResponseEntity<?> validation = bindLoggedInDepository(inventory, request);
        if (validation != null) {
            return validation;
        }
        if (!expectedOperation.equals(inventory.getOperationType()) || inventory.getQuantityInStock() <= 0) {
            return ResponseEntity.badRequest().body(Collections.singletonMap("message", "仅支持数量大于零的" + expectedOperation));
        }
        int sourceDepositoryId = forPC ? inventory.getDepositoryId() : qrDepositoryId;
        if (sourceDepositoryId != 1 && sourceDepositoryId != 2) {
            return ResponseEntity.badRequest().body(Collections.singletonMap("message", "二维码来源仓库无效"));
        }
        try {
            inventoryOperationService.stockOutAndCreateRecord(inventory, sourceDepositoryId, forPC);
            String message = "返库".equals(expectedOperation) ? "Stock-return successful" : "Stock-out successful";
            return ResponseEntity.ok(Collections.singletonMap("message", message));
        } catch (OperationAlreadyDoneException | IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Collections.singletonMap("message", e.getMessage()));
        } catch (InventoryOperationException e) {
            Map<String, Object> body = new HashMap<>();
            body.put("message", e.getMessage());
            body.put("transactionRolledBack", true);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
        }
    }

    @PostMapping("/stockOut")
    public ResponseEntity<?> stockOut(@RequestBody BearingInventory inventory, HttpServletRequest request) {
        ResponseEntity<?> depositoryValidation = bindLoggedInDepository(inventory, request);
        if (depositoryValidation != null) {
            return depositoryValidation;
        }
        if (BearingInventory.requiresOutboundRecord(inventory.getOperationType())) {
            return outdatedStockOutPage(inventory.getOperationType());
        }
        try {
            bearingInventoryService.stockOut(inventory);
            return ResponseEntity.ok(Collections.singletonMap("message", "Stock-out successful"));
        } catch (OperationAlreadyDoneException e) {
            // 返回一个错误响应
            return ResponseEntity
                    .status(HttpStatus.CONFLICT)
                    .body(Collections.singletonMap("message", e.getMessage()));
        } catch (InventoryOperationException e) {
            Map<String, Object> body = new HashMap<>();
            body.put("message", e.getMessage());
            body.put("transactionRolledBack", true);
            return ResponseEntity
                    .status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(body);
        }
    }

    /**
     * 库存操作必须以登录账号所属仓库为准。请求体中的 depositoryId 属于客户端输入，
     * 不能决定库存落库仓；扫码页仍可用它保留二维码的来源仓记录。
     */
    private ResponseEntity<?> bindLoggedInDepository(BearingInventory inventory, HttpServletRequest request) {
        UserToken userToken = (UserToken) request.getAttribute("userToken");
        if (userToken == null || userToken.getUser() == null || userToken.getUser().getDepositoryId() == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Collections.singletonMap("message", "未获取到登录账号的仓库信息"));
        }
        int depositoryId = userToken.getUser().getDepositoryId();
        if (depositoryId != 1 && depositoryId != 2) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Collections.singletonMap("message", "当前账号未绑定可操作仓库"));
        }
        inventory.setDepositoryId(depositoryId);
        return null;
    }
    // 旧页面会在扣库后另发流水请求，出库和返库必须先刷新再提交。
    private ResponseEntity<?> outdatedStockOutPage(String operation) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Collections.singletonMap("message", operation + "页面已更新，请刷新页面后重新" + operation));
    }

    @PostMapping("/stockOutForPC")
    public ResponseEntity<?> stockOutForPC(@RequestBody BearingInventory inventory) {
        if (BearingInventory.requiresOutboundRecord(inventory.getOperationType())) {
            return outdatedStockOutPage(inventory.getOperationType());
        }
        try {
            bearingInventoryService.stockOutForPC(inventory);
            return ResponseEntity.ok(Collections.singletonMap("message", "Stock-out successful"));
        } catch (OperationAlreadyDoneException e) {
            // 返回一个错误响应
            return ResponseEntity
                    .status(HttpStatus.CONFLICT)
                    .body(Collections.singletonMap("message", e.getMessage()));
        } catch (InventoryOperationException e) {
            Map<String, Object> body = new HashMap<>();
            body.put("message", e.getMessage());
            body.put("transactionRolledBack", true);
            return ResponseEntity
                    .status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(body);
        }
    }
    @GetMapping("/panKu/{boxText}/{boxNumber}/{depositoryId}")
    public ResponseEntity<?> panKu(@PathVariable String boxText,
                                   @PathVariable String boxNumber,
                                   @PathVariable int depositoryId) {
        try {
            // 这里调用service层方法获取盘库相关的数据
            InventoryInfo inventoryInfo = bearingInventoryService.getInventoryInfo(boxText, boxNumber, depositoryId);
            System.out.println(inventoryInfo);
            if (inventoryInfo != null) {
                return ResponseEntity.ok(inventoryInfo);
            } else {
                return ResponseEntity.notFound().build();
            }
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Collections.singletonMap("error", e.getMessage()));
        }
    }

}
