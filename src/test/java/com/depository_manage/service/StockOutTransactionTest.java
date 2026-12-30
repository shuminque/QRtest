package com.depository_manage.service;

import com.depository_manage.controller.BearingInventoryController;
import com.depository_manage.entity.BearingInventory;
import com.depository_manage.pojo.UserP;
import com.depository_manage.security.bean.UserToken;
import com.depository_manage.service.impl.BearingServiceImpl;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit4.SpringRunner;

import javax.sql.DataSource;
import java.util.EnumSet;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@RunWith(SpringRunner.class)
@ContextConfiguration(classes = {BearingRecordUndoTest.DatabaseConfig.class, BearingServiceImpl.class,
        BearingRecordWriterService.class, InventoryOperationService.class, BearingInventoryController.class})
public class StockOutTransactionTest {
    @Autowired private DataSource dataSource;
    @Autowired private BearingInventoryController controller;
    private JdbcTemplate jdbc;

    @Before
    public void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE TABLE bearing_inventory (id INT PRIMARY KEY, box_text VARCHAR, "
                + "depository_id INT, quantity_in_stock INT, total_boxes INT)");
        jdbc.execute("CREATE TABLE product_ids (box_text VARCHAR, box_number VARCHAR, iter INT, "
                + "depository_id INT, is_stocked INT, quantity INT)");
        jdbc.execute("CREATE TABLE bearings (box_text VARCHAR, depository VARCHAR, model VARCHAR, pair INT)");
        jdbc.execute("CREATE TABLE bearing_records (id INT AUTO_INCREMENT PRIMARY KEY, transaction_type VARCHAR, "
                + "box_text VARCHAR, box_number VARCHAR, quantity INT, time TIMESTAMP, operator VARCHAR, "
                + "depository VARCHAR, storage_location VARCHAR, customer VARCHAR, outer_inner_ring VARCHAR, "
                + "model VARCHAR, product_category VARCHAR, steel_type VARCHAR, steel_grade VARCHAR, remarks VARCHAR, "
                + "iter INT, size VARCHAR, dissolve VARCHAR, pair INT, state VARCHAR, current_depository VARCHAR, "
                + "single_eight DOUBLE, mode VARCHAR)");
        jdbc.update("INSERT INTO bearing_inventory VALUES (1,'ZPA',2,30000,2)");
        jdbc.update("INSERT INTO product_ids VALUES ('ZPA','461',2,2,1,15000)");
        jdbc.update("INSERT INTO bearings VALUES ('ZPA','ZAB','local',NULL), ('PA','SAB','source',195)");
    }

    private MockHttpServletRequest request() {
        return request(2);
    }

    private MockHttpServletRequest request(int warehouse) {
        UserP user = mock(UserP.class);
        when(user.getDepositoryId()).thenReturn(warehouse);
        UserToken token = mock(UserToken.class);
        when(token.getUser()).thenReturn(user);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("userToken", token);
        return request;
    }

    private BearingInventory box() {
        BearingInventory box = new BearingInventory();
        box.setBoxText("ZPA");
        box.setBoxNumber("461");
        box.setIter(2);
        box.setDepositoryId(2);
        box.setOperationType("出库");
        box.setQuantityInStock(15000);
        return box;
    }

    private void assertStock(int stocked, int records) {
        assertEquals(stocked, jdbc.queryForObject("SELECT is_stocked FROM product_ids", Integer.class).intValue());
        assertEquals(1 + stocked, jdbc.queryForObject("SELECT total_boxes FROM bearing_inventory", Integer.class).intValue());
        assertEquals(15000 * (1 + stocked), jdbc.queryForObject(
                "SELECT quantity_in_stock FROM bearing_inventory", Integer.class).intValue());
        assertEquals(records, jdbc.queryForObject(
                "SELECT COUNT(*) FROM bearing_records WHERE transaction_type IN ('出库','返库')", Integer.class).intValue());
    }

    @Test
    public void scannerCommitsOnceAndPcRetryCannotDeductTwice() {
        assertEquals(HttpStatus.OK, controller.stockOutWithRecord(box(), request()).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, controller.stockOutForPCWithRecord(box(), request()).getStatusCode());
        assertStock(0, 1);
        assertEquals("local", jdbc.queryForObject("SELECT model FROM bearing_records WHERE box_text='ZPA' "
                + "AND box_number='461' AND iter=2 AND depository='ZAB' AND current_depository='ZAB' "
                + "AND quantity=15000 AND state='正常' AND pair=0 AND time IS NOT NULL", String.class));
    }

    @Test
    public void failedInsertRollsBackBothInventoryAndBoxOnBothClients() {
        jdbc.execute("ALTER TABLE bearing_records ADD CONSTRAINT fail_insert CHECK (transaction_type <> '出库')");
        ResponseEntity<?> scanner = controller.stockOutWithRecord(box(), request());
        assertRolledBack(scanner);
        assertRolledBack(controller.stockOutForPCWithRecord(box(), request()));
        jdbc.execute("ALTER TABLE bearing_records DROP CONSTRAINT fail_insert");
        assertEquals(HttpStatus.OK, controller.stockOutForPCWithRecord(box(), request()).getStatusCode());
        assertStock(0, 1);
    }

    private void assertRolledBack(ResponseEntity<?> response) {
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        assertEquals(Boolean.TRUE, ((Map<?, ?>) response.getBody()).get("transactionRolledBack"));
        assertStock(1, 0);
    }

    @Test
    public void missingMasterDataCannotLeaveAnUnrecordedStockOut() {
        jdbc.update("DELETE FROM bearings");
        assertRolledBack(controller.stockOutWithRecord(box(), request()));
    }

    private void transferIn() {
        jdbc.update("INSERT INTO bearing_records (transaction_type,box_text,box_number,iter,state,time) "
                + "VALUES ('转入','ZPA','461',2,'保留',CURRENT_TIMESTAMP)");
    }

    @Test
    public void scannerUsesQrSourceForMasterDataAndLoggedInWarehouseForStock() {
        transferIn();
        BearingInventory scanned = box();
        scanned.setDepositoryId(1);
        assertEquals(HttpStatus.OK, controller.stockOutWithRecord(scanned, request()).getStatusCode());
        assertStock(0, 1);
        assertEquals("source", jdbc.queryForObject("SELECT model FROM bearing_records WHERE transaction_type='出库' "
                + "AND box_text='ZPA' AND depository='SAB' AND current_depository='ZAB' AND state='保留' AND pair=195",
                String.class));
    }

    @Test
    public void pcKeepsTheOriginalOutPCTransferRule() {
        transferIn();
        assertEquals(HttpStatus.OK, controller.stockOutForPCWithRecord(box(), request()).getStatusCode());
        assertStock(0, 1);
        assertEquals("local", jdbc.queryForObject("SELECT model FROM bearing_records WHERE transaction_type='出库' "
                + "AND depository='SAB' AND current_depository='ZAB' AND state='保留'", String.class));
    }

    @Test
    public void rejectsWrongOperationInvalidQuantityMissingLoginAndInsufficientStock() {
        BearingInventory input = box();
        input.setOperationType("转出");
        assertEquals(HttpStatus.BAD_REQUEST, controller.stockOutWithRecord(input, request()).getStatusCode());
        input.setOperationType("返库");
        assertEquals(HttpStatus.BAD_REQUEST, controller.stockOutForPCWithRecord(input, request()).getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, controller.stockOutWithRecord(box(), new MockHttpServletRequest()).getStatusCode());
        input = box();
        input.setQuantityInStock(0);
        assertEquals(HttpStatus.BAD_REQUEST, controller.stockOutForPCWithRecord(input, request()).getStatusCode());
        input.setQuantityInStock(45000);
        assertEquals(HttpStatus.CONFLICT, controller.stockOutWithRecord(input, request()).getStatusCode());
        assertStock(1, 0);
    }

    @Test
    public void stalePagesCannotDeductWithoutWritingARecord() {
        assertEquals(HttpStatus.CONFLICT, controller.stockOut(box(), request()).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, controller.stockOutForPC(box()).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, controller.stockOut(returnBox(), request()).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, controller.stockOutForPC(returnBox()).getStatusCode());
        assertStock(1, 0);
    }

    @Test
    public void simultaneousScannerAndPcOnlyCommitOneStockOut() throws Exception {
        assertConcurrentSubmission(false);
    }

    @Test
    public void simultaneousScannerAndPcOnlyCommitOneReturn() throws Exception {
        assertConcurrentSubmission(true);
    }

    private void assertConcurrentSubmission(boolean returning) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier start = new CyclicBarrier(2);
        try {
            Future<HttpStatus> scanner = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return returning ? controller.stockReturnWithRecord(returnBox(), request()).getStatusCode()
                        : controller.stockOutWithRecord(box(), request()).getStatusCode();
            });
            Future<HttpStatus> pc = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return returning ? controller.stockReturnForPCWithRecord(returnBox(), request()).getStatusCode()
                        : controller.stockOutForPCWithRecord(box(), request()).getStatusCode();
            });
            HttpStatus first = scanner.get(10, TimeUnit.SECONDS);
            HttpStatus second = pc.get(10, TimeUnit.SECONDS);
            assertEquals(EnumSet.of(HttpStatus.OK, HttpStatus.CONFLICT), EnumSet.of(first, second));
            assertStock(0, 1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void scannerTransferOutStillUsesTheExistingInventoryStep() {
        BearingInventory input = box();
        input.setOperationType("转出");
        assertEquals(HttpStatus.OK, controller.stockOut(input, request()).getStatusCode());
        assertStock(0, 0);
    }

    @Test
    public void pcTransferOutStillUsesTheExistingInventoryStep() {
        BearingInventory input = box();
        input.setOperationType("转出");
        assertEquals(HttpStatus.OK, controller.stockOutForPC(input).getStatusCode());
        assertStock(0, 0);
    }

    private BearingInventory returnBox() {
        BearingInventory input = box();
        input.setOperationType("返库");
        return input;
    }

    @Test
    public void returnCanBeRestockedAndThenShippedOnce() {
        assertEquals(HttpStatus.OK, controller.stockReturnWithRecord(returnBox(), request()).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, controller.stockReturnForPCWithRecord(returnBox(), request()).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, controller.stockOutWithRecord(box(), request()).getStatusCode());
        assertStock(0, 1);
        assertEquals("local", jdbc.queryForObject("SELECT model FROM bearing_records WHERE transaction_type='返库' "
                + "AND box_text='ZPA' AND box_number='461' AND iter=2 AND quantity=15000 AND pair=0 "
                + "AND depository='ZAB' AND current_depository='ZAB' AND state='正常'", String.class));
        BearingInventory in = box();
        in.setOperationType("入库");
        assertEquals(HttpStatus.OK, controller.stockInWithRecord(in, request()).getStatusCode());
        assertStock(1, 1);
        assertEquals(HttpStatus.OK, controller.stockOutForPCWithRecord(box(), request()).getStatusCode());
        assertStock(0, 2);
        assertEquals("返库,入库,出库", String.join(",", jdbc.queryForList(
                "SELECT transaction_type FROM bearing_records ORDER BY id", String.class)));
    }

    @Test
    public void returnInsertFailureRollsBackBothClientsAndAllowsRetry() {
        jdbc.execute("ALTER TABLE bearing_records ADD CONSTRAINT fail_return CHECK (transaction_type <> '返库')");
        assertRolledBack(controller.stockReturnWithRecord(returnBox(), request()));
        assertRolledBack(controller.stockReturnForPCWithRecord(returnBox(), request()));
        jdbc.execute("ALTER TABLE bearing_records DROP CONSTRAINT fail_return");
        assertEquals(HttpStatus.OK, controller.stockReturnForPCWithRecord(returnBox(), request()).getStatusCode());
        assertStock(0, 1);
    }

    @Test
    public void missingReturnMasterDataCannotLeaveAnUnrecordedDeduction() {
        jdbc.update("DELETE FROM bearings");
        assertRolledBack(controller.stockReturnWithRecord(returnBox(), request()));
        assertRolledBack(controller.stockReturnForPCWithRecord(returnBox(), request()));
    }

    @Test
    public void pcReturnAfterTransferKeepsLocalPlantUnlikePcStockOut() {
        transferIn();
        BearingInventory input = returnBox();
        input.setDepositoryId(1);
        assertEquals(HttpStatus.OK, controller.stockReturnForPCWithRecord(input, request()).getStatusCode());
        assertStock(0, 1);
        assertEquals("local", jdbc.queryForObject("SELECT model FROM bearing_records WHERE transaction_type='返库' "
                + "AND depository='ZAB' AND current_depository='ZAB' AND state='保留'", String.class));
    }

    @Test
    public void scannerReturnAfterTransferRetainsQrPlantAndDeductsLocalStock() {
        transferIn();
        BearingInventory scanned = returnBox();
        scanned.setDepositoryId(1);
        assertEquals(HttpStatus.OK, controller.stockReturnWithRecord(scanned, request()).getStatusCode());
        assertStock(0, 1);
        assertEquals("source", jdbc.queryForObject("SELECT model FROM bearing_records WHERE transaction_type='返库' "
                + "AND box_text='ZPA' AND depository='SAB' AND current_depository='ZAB' AND state='保留' AND pair=195",
                String.class));
    }

    @Test
    public void scannerReturnUsesOriginalZabLabelEvenWithoutTransferHistory() {
        jdbc.update("UPDATE bearing_inventory SET box_text='PA', depository_id=1");
        jdbc.update("UPDATE product_ids SET box_text='PA', depository_id=1");
        BearingInventory scanned = returnBox();
        scanned.setBoxText("PA");
        assertEquals(HttpStatus.OK, controller.stockReturnWithRecord(scanned, request(1)).getStatusCode());
        assertStock(0, 1);
        assertEquals("local", jdbc.queryForObject("SELECT model FROM bearing_records WHERE transaction_type='返库' "
                + "AND box_text='PA' AND depository='ZAB' AND current_depository='SAB'", String.class));
    }

    @Test
    public void returnRejectsInvalidRequestsWithoutChangingStock() {
        assertEquals(HttpStatus.BAD_REQUEST, controller.stockReturnWithRecord(box(), request()).getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, controller.stockReturnForPCWithRecord(returnBox(),
                new MockHttpServletRequest()).getStatusCode());
        BearingInventory input = returnBox();
        input.setDepositoryId(0);
        assertEquals(HttpStatus.BAD_REQUEST, controller.stockReturnWithRecord(input, request()).getStatusCode());
        input = returnBox();
        input.setQuantityInStock(0);
        assertEquals(HttpStatus.BAD_REQUEST, controller.stockReturnForPCWithRecord(input, request()).getStatusCode());
        input.setQuantityInStock(45000);
        assertEquals(HttpStatus.CONFLICT, controller.stockReturnWithRecord(input, request()).getStatusCode());
        assertStock(1, 0);
    }
}
