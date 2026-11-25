package com.depository_manage.service;

import com.depository_manage.exception.InventoryOperationException;
import com.depository_manage.mapper.BearingRecordMapper;
import com.depository_manage.service.impl.BearingInventoryServiceImpl;
import com.depository_manage.service.impl.BearingRecordServiceImpl;
import com.depository_manage.service.impl.ProductIdServiceImpl;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit4.SpringRunner;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.persistence.EntityNotFoundException;
import javax.sql.DataSource;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(SpringRunner.class)
@ContextConfiguration(classes = BearingRecordUndoTest.DatabaseConfig.class)
public class BearingRecordUndoTest {
    private static final String BOX = "ZTEST";
    private static final String NUMBER = "1034";

    @Autowired
    private BearingRecordService recordService;
    @Autowired
    private DataSource dataSource;
    private JdbcTemplate jdbc;

    @Before
    public void createTables() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE TABLE bearing_records (id INT PRIMARY KEY, transaction_type VARCHAR(10), "
                + "box_text VARCHAR(20), box_number VARCHAR(10), quantity INT, time TIMESTAMP, "
                + "depository VARCHAR(3), current_depository VARCHAR(3), iter INT)");
        jdbc.execute("CREATE TABLE bearing_inventory (id INT PRIMARY KEY, box_text VARCHAR(20), "
                + "box_number VARCHAR(10), quantity_in_stock INT, total_boxes INT, depository_id INT)");
        jdbc.execute("CREATE TABLE product_ids (box_text VARCHAR(20), box_number VARCHAR(10), "
                + "depository_id INT, iter INT, quantity INT, is_stocked INT, "
                + "PRIMARY KEY (box_text, box_number, depository_id, iter))");
    }

    @Test
    public void undoFirstInboundKeepsTheIssuedNumber() {
        addTransaction(1, "入库");
        addStockedStatus(BOX, 2, 1);
        addInventory(3000, 1);

        recordService.deleteBearingRecordById(1);

        assertEquals(0, recordCount());
        assertEquals(0, stocked());
        assertEquals(Integer.valueOf(3000), jdbc.queryForObject("SELECT quantity FROM product_ids", Integer.class));
        assertInventory(0, 0);
    }

    @Test
    public void undoLatestOutboundRestoresStockAndUsesIdToBreakTimestampTies() {
        addTransaction(1, "入库");
        addTransaction(2, "出库");
        jdbc.update("INSERT INTO bearing_records VALUES (3, '入库', ?, ?, 3000, CURRENT_TIMESTAMP, 'ZAB', 'ZAB', 2)",
                BOX, NUMBER);
        addStockedStatus(BOX, 2, 0);
        addInventory(3000, 1);

        recordService.deleteBearingRecordById(2);

        assertEquals(2, recordCount());
        assertEquals(1, stocked());
        assertInventory(6000, 2);
    }

    @Test
    public void refusesToUndoEarlierTransaction() {
        addTransaction(1, "入库");
        addTransaction(2, "返库");
        addTransaction(3, "入库");
        addTransaction(4, "出库");
        addStockedStatus(BOX, 2, 0);
        addInventory(0, 0);

        assertBlocked(2, "最后一笔");
        assertEquals(4, recordCount());
        assertEquals(0, stocked());
        assertInventory(0, 0);
    }

    @Test
    public void refusesToUndoCrossWarehouseMovement() {
        jdbc.update("INSERT INTO bearing_records VALUES (1, '转入', ?, ?, 3000, CURRENT_TIMESTAMP, 'SAB', 'ZAB', 1)",
                BOX, NUMBER);
        addStockedStatus(BOX, 2, 1);
        addInventory(3000, 1);

        assertBlocked(1, "转仓流水");
        assertEquals(1, recordCount());
        assertEquals(1, stocked());
        assertInventory(3000, 1);
    }

    @Test
    public void refusesToRestoreStockIfTheOtherWarehouseAlreadyHasTheBox() {
        addTransaction(1, "入库");
        addTransaction(2, "出库");
        addStockedStatus(BOX, 2, 0);
        addStockedStatus("TEST", 1, 1);
        addInventory(0, 0);

        assertBlocked(2, "另一仓库");
        assertEquals(2, recordCount());
        assertEquals(0, stocked());
        assertInventory(0, 0);
    }

    @Test
    public void refusesWhenTheIdIsMissingOrItsStateDisagreesWithTheLedger() {
        addTransaction(1, "入库");
        addInventory(3000, 1);

        assertBlocked(1, "ID 表");
        addStockedStatus(BOX, 2, 0);
        assertBlocked(1, "ID 表");
        assertEquals(1, recordCount());
        assertEquals(0, stocked());
        assertInventory(3000, 1);
    }

    @Test
    public void rollsBackTheIdUpdateIfUndoWouldMakeInventoryNegative() {
        addTransaction(1, "入库");
        addStockedStatus(BOX, 2, 1);
        addInventory(1000, 1);

        assertBlocked(1, "库存数量或箱数");
        assertEquals(1, recordCount());
        assertEquals(1, stocked());
        assertInventory(1000, 1);
    }

    @Test
    public void twoConcurrentRequestsUndoTheSameTransactionOnlyOnce() throws Exception {
        addTransaction(1, "入库");
        addTransaction(2, "出库");
        addStockedStatus(BOX, 2, 0);
        addInventory(0, 0);

        CyclicBarrier start = new CyclicBarrier(2);
        Callable<Integer> undo = () -> {
            start.await(5, TimeUnit.SECONDS);
            try {
                recordService.deleteBearingRecordById(2);
                return 1;
            } catch (EntityNotFoundException | InventoryOperationException e) {
                return 0;
            }
        };
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> first = executor.submit(undo);
            Future<Integer> second = executor.submit(undo);
            assertEquals(1, first.get(10, TimeUnit.SECONDS) + second.get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }

        assertEquals(1, recordCount());
        assertEquals(1, stocked());
        assertInventory(3000, 1);
    }

    private void addTransaction(int id, String type) {
        jdbc.update("INSERT INTO bearing_records VALUES (?, ?, ?, ?, 3000, "
                + "TIMESTAMP '2024-06-01 10:00:00', 'ZAB', 'ZAB', 1)", id, type, BOX, NUMBER);
    }

    private void addStockedStatus(String boxText, int depositoryId, int stocked) {
        jdbc.update("INSERT INTO product_ids VALUES (?, ?, ?, 1, 3000, ?)", boxText, NUMBER, depositoryId, stocked);
    }

    private void addInventory(int quantity, int boxes) {
        jdbc.update("INSERT INTO bearing_inventory VALUES (1, ?, ?, ?, ?, 2)", BOX, NUMBER, quantity, boxes);
    }

    private void assertBlocked(int id, String message) {
        InventoryOperationException exception = assertThrows(InventoryOperationException.class,
                () -> recordService.deleteBearingRecordById(id));
        assertTrue(exception.getMessage(), exception.getMessage().contains(message));
    }

    private int recordCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM bearing_records", Integer.class);
    }

    private int stocked() {
        return jdbc.queryForObject("SELECT is_stocked FROM product_ids WHERE depository_id = 2 AND iter = 1",
                Integer.class);
    }

    private void assertInventory(int quantity, int boxes) {
        assertEquals(Integer.valueOf(quantity),
                jdbc.queryForObject("SELECT quantity_in_stock FROM bearing_inventory", Integer.class));
        assertEquals(Integer.valueOf(boxes), jdbc.queryForObject("SELECT total_boxes FROM bearing_inventory", Integer.class));
    }

    @Configuration
    @EnableTransactionManagement
    @MapperScan(basePackageClasses = BearingRecordMapper.class)
    @Import({BearingRecordServiceImpl.class, BearingInventoryServiceImpl.class, ProductIdServiceImpl.class})
    static class DatabaseConfig {
        @Bean
        public DataSource dataSource() {
            return new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true).build();
        }

        @Bean
        public DataSourceTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        public SqlSessionFactory sqlSessionFactory(DataSource dataSource) throws Exception {
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(dataSource);
            return factory.getObject();
        }
    }
}
