package com.loom.user.service;

import com.loom.user.UserTestApplication;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 老库补列迁移（{@code users.quota_limit}）的幂等性。
 *
 * <h3>为什么这个测试要动 DDL</h3>
 * 迁移类的<b>全部价值</b>就在"列不存在时才加、存在时什么都不做"这两条分支上；
 * 只测"跑一遍不报错"等于什么都没测（那种写法在有列、没列、加两次三种情况下都通过）。
 * 所以第二个用例<b>真的把列删掉</b>，让迁移去补，再跑一次确认它不再动手。
 *
 * <p>风险与对策：MySQL 的 DDL 会隐式提交，{@code @Transactional} 回滚不了它，
 * 所以删列期间同模块的其它用例会读到一个缺列的 {@code users} 表。
 * 这里用 {@code try/finally} 把列<b>无论如何</b>还回去（连"迁移自己抛异常"那条路也覆盖），
 * 并且 surefire 默认串行执行测试类，不会真有并发的读写撞进这个窗口。
 */
@SpringBootTest(classes = UserTestApplication.class)
class UserQuotaLimitMigrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private UserQuotaLimitMigration migration;

    @Test
    @DisplayName("★ 列已存在：跑一次、再跑一次都是空转，列还是只有一列")
    void noOpWhenColumnAlreadyExists() {
        assertThat(columnCount()).isEqualTo(1);

        assertThatCode(this::runMigration).doesNotThrowAnyException();
        assertThatCode(this::runMigration).doesNotThrowAnyException();

        assertThat(columnCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("★ 老库补列：缺列时 ALTER 一次就够，再跑一遍什么都不做（幂等）")
    void addsMissingColumnExactlyOnce() {
        try {
            dropColumn();
            assertThat(columnCount()).isZero();

            runMigration();
            assertThat(columnCount()).isEqualTo(1);

            // 第二次：幂等 —— 不重复加、不抛错
            assertThatCode(this::runMigration).doesNotThrowAnyException();
            assertThat(columnCount()).isEqualTo(1);
        } finally {
            // 把列还回去，别把同模块后面的用例连坐（缺列时 MyBatis-Plus 的 SELECT 会直接报错）
            if (columnCount() == 0) {
                runMigration();
            }
        }
    }

    // ------------------------------------------------------------ 辅助

    private void runMigration() {
        migration.run(new DefaultApplicationArguments(new String[0]));
    }

    /** {@code users} 表上叫 {@code quota_limit} 的列有几列（正常只可能是 0 或 1） */
    private int columnCount() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'users' "
                        + "AND COLUMN_NAME = 'quota_limit'",
                Integer.class);
        return count == null ? 0 : count;
    }

    private void dropColumn() {
        if (columnCount() > 0) {
            jdbc.execute("ALTER TABLE users DROP COLUMN quota_limit");
        }
    }
}
