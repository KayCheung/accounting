package com.kltb.accounting.core.shared.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TextUtil 单元测试
 */
class TextUtilTest {

    @Test
    @DisplayName("truncateForDb: 超长严格截断到列长度，不追加省略号")
    void truncateForDb_tests() {
        String longText = "a".repeat(300);

        String truncated = TextUtil.truncateForDb(longText, 255);
        assertThat(truncated).hasSize(255);
        assertThat(truncated).doesNotEndWith("...");

        // 未超长时原样返回
        assertThat(TextUtil.truncateForDb("abc", 255)).isEqualTo("abc");
        // null 视为空串，避免写入 NOT NULL 列时被忽略而走数据库默认值
        assertThat(TextUtil.truncateForDb(null, 32)).isEmpty();
        // 非正数长度返回空串
        assertThat(TextUtil.truncateForDb("abc", 0)).isEmpty();
    }

    @Test
    @DisplayName("truncateMessage: 压缩换行与制表符后截断，结果严格不超过列长度")
    void truncateMessage_tests() {
        String sqlError = "### Error updating database.\nCause: java.sql.SQLException:\n\tField 'trading_code' doesn't have a default value";

        String truncated = TextUtil.truncateMessage(sqlError, 255);
        assertThat(truncated).doesNotContain("\n").doesNotContain("\t");
        assertThat(truncated).startsWith("### Error updating database. Cause: java.sql.SQLException: Field");

        String longMessage = "x\n".repeat(500);
        assertThat(TextUtil.truncateMessage(longMessage, 255)).hasSize(255);
        assertThat(TextUtil.truncateMessage(null, 255)).isEmpty();
    }
}
