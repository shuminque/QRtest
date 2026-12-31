package com.depository_manage.service;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit4.SpringRunner;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;

@RunWith(SpringRunner.class)
@ContextConfiguration(classes = BearingRecordUndoTest.DatabaseConfig.class)
public class EveryPairReportTest {
    @Autowired private DataSource dataSource;
    @Autowired private BearingRecordService service;
    private JdbcTemplate jdbc;

    @Before
    public void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE TABLE bearings (depository VARCHAR, box_text VARCHAR, pair INT, "
                + "model VARCHAR, outer_inner_ring VARCHAR, steel_type VARCHAR, customer VARCHAR, "
                + "size VARCHAR, steel_grade VARCHAR, UNIQUE (box_text, depository))");
        jdbc.execute("CREATE TABLE bearing_records (current_depository VARCHAR, box_text VARCHAR, "
                + "model VARCHAR, outer_inner_ring VARCHAR, state VARCHAR, time TIMESTAMP, "
                + "transaction_type VARCHAR, quantity INT)");
    }

    private Map<String, Object> report() {
        List<Map<String, Object>> rows = service.getEveryPairData("ZAB", "2026-10-01", "2026-12-31", "正常");
        assertEquals(1, rows.size());
        return rows.get(0);
    }

    private void quantity(Map<String, Object> row, String field, int expected) {
        assertEquals(field, expected, ((Number) row.get(field)).intValue());
    }

    @Test
    public void countsEachPrefixOnceEvenWhenModelAndRingAreIdentical() {
        jdbc.update("INSERT INTO bearings (depository, box_text, pair, model, outer_inner_ring) VALUES "
                + "('ZAB','Z50B',111,'M','LB'), ('ZAB','Z50-1B',111,'M','LB'), "
                + "('SAB','Z50B',111,'M','LB')");
        jdbc.update("INSERT INTO bearing_records VALUES "
                + "('ZAB','Z50B','M','LB','正常','2026-09-30','入库',118096), "
                + "('ZAB','Z50B','M','LB','正常','2026-10-02','入库',5536), "
                + "('ZAB','Z50B','M','LB','正常','2026-10-03','出库',19768), "
                + "('ZAB','Z50-1B','M','LB','正常','2026-10-04','出库',19768), "
                + "('ZAB','Z50B','M','LB','正常','2026-11-01','转入',300), "
                + "('ZAB','Z50B','M','LB','正常','2026-11-02','转出',200), "
                + "('ZAB','Z50-1B','M','LB','正常','2026-12-31 23:59:59','返库',100), "
                + "('SAB','Z50B','M','LB','正常','2026-11-03','入库',500), "
                + "('ZAB','Z50B','M','LB','死库','2026-11-03','入库',500), "
                + "('ZAB','Z50B','M','LB','正常','2027-01-01','入库',500)");

        Map<String, Object> row = report();
        quantity(row, "前月末在库_LB", 118096);
        quantity(row, "入库_LB", 5536);
        quantity(row, "出库_LB", 39536);
        quantity(row, "转入_LB", 300);
        quantity(row, "转出_LB", 200);
        quantity(row, "返库_LB", 100);
        quantity(row, "当月在库_LB", 84096);
        quantity(row, "出库_LA", 0);
    }

    @Test
    public void splitsByEachMaterialAndCustomerKeyWithoutSharingBalancesAcrossRows() {
        jdbc.update("INSERT INTO bearings (depository, box_text, pair, model, outer_inner_ring, "
                + "steel_type, steel_grade, customer) VALUES "
                + "('ZAB','A',142,'6202','LA','江阴材','S1','合肥'), "
                + "('ZAB','B',142,'6202','LA','江阴材','S2','合肥'), "
                + "('ZAB','C',142,'6202','LA','宝钢材','S1','合肥'), "
                + "('ZAB','D',142,'6202','LA','江阴材','S1','昆山'), "
                + "('ZAB','E',143,'6202','LA','江阴材','S1','合肥'), "
                + "('ZAB','F',142,'6202','LB','江阴材','S1','合肥')");
        jdbc.update("INSERT INTO bearing_records VALUES "
                + "('ZAB','A','6202','LA','正常','2026-09-30','入库',3000), "
                + "('ZAB','A','6202','LA','正常','2026-10-01 00:00:00','出库',2000), "
                + "('ZAB','F','6202','LB','正常','2026-10-02','入库',2000), "
                + "('ZAB','F','6202','LB','正常','2026-10-03','出库',2000), "
                + "('ZAB','B','6202','LA','正常','2026-09-30','转入',17000), "
                + "('ZAB','B','6202','LA','正常','2026-10-03','出库',16200), "
                + "('ZAB','C','6202','LA','正常','2026-10-04','入库',310), "
                + "('ZAB','D','6202','LA','正常','2026-10-05','转入',420)");

        List<Map<String, Object>> rows = service.getEveryPairData("ZAB", "2026-10-01", "2026-12-31", "正常");
        assertEquals(5, rows.size());
        for (Map<String, Object> row : rows) {
            int opening = 0, closing = 0, outLA = 0, outLB = 0;
            if ("宝钢材".equals(row.get("钢厂"))) {
                closing = 310;
            } else if ("昆山".equals(row.get("客户"))) {
                closing = 420;
            } else if ("S2".equals(row.get("材质"))) {
                opening = 17000;
                closing = 800;
                outLA = 16200;
            } else if (Integer.valueOf(142).equals(row.get("PAIR"))) {
                opening = 3000;
                closing = 1000;
                outLA = 2000;
                outLB = 2000;
            }
            quantity(row, "前月末在库_LA", opening);
            quantity(row, "当月在库_LA", closing);
            quantity(row, "出库_LA", outLA);
            quantity(row, "出库_LB", outLB);
            quantity(row, "当月在库_LB", 0);
        }
    }

    @Test
    public void keepsDifferentModelsInOnePairWithSeparateRingTotals() {
        jdbc.update("INSERT INTO bearings (depository, box_text, pair, model, outer_inner_ring) VALUES "
                + "('ZAB','ZFVXA',156,'6301','LA'), ('ZAB','ZHQWA',156,'6201','LA'), "
                + "('ZAB','ZHQWB',156,'6201','LB')");
        jdbc.update("INSERT INTO bearing_records VALUES "
                + "('ZAB','ZFVXA','6301','LA','正常','2026-10-07','出库',8800), "
                + "('ZAB','ZHQWA','6201','LA','正常','2026-10-28','出库',224000), "
                + "('ZAB','ZHQWB','6201','LB','正常','2026-10-28','出库',224000)");

        Map<String, Object> row = report();
        assertEquals("6301", row.get("型号"));
        quantity(row, "出库_LA", 232800);
        quantity(row, "出库_LB", 224000);
    }
}
