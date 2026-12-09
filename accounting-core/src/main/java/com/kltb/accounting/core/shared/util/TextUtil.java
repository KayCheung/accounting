package com.kltb.accounting.core.shared.util;

import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.core.util.StrUtil;

import java.util.regex.Pattern;

/**
 * 文本公共工具类
 * <p>
 * 统一承载"按数据库列长度安全截断"等文本处理逻辑，各业务类不再各自实现，保证截断语义一致。
 * <p>
 * 长度截断复用 Hutool {@link CharSequenceUtil#subPre(CharSequence, int)}，而不是
 * {@link CharSequenceUtil#maxLength(CharSequence, int)}：后者超长时会在末尾追加 "..."，
 * 结果长度为 maxLength + 3，写入 VARCHAR(maxLength) 列仍会触发 MySQL DataTruncation，不能直接用于列长兜底。
 */
public final class TextUtil {

    /**
     * 连续换行/回车/制表符（异常信息中的 SQL 堆栈换行压缩为单空格）
     */
    private static final Pattern BLANK_PATTERN = Pattern.compile("[\\r\\n\\t]+");

    private TextUtil() {
        // 私有构造，工具类禁止实例化
    }

    /**
     * 按最大长度严格截断文本，保证返回长度不超过 maxLength（不追加省略号）
     * <p>
     * 适用于数据库定长列兜底写入：超过列长度会抛出 Data truncation，必须先截断。
     *
     * @param text      原始文本，null 视为空串
     * @param maxLength 最大长度（对应数据库列长度），非正数时返回空串
     * @return 截断后的文本
     */
    public static String truncateForDb(String text, int maxLength) {
        if (maxLength <= 0) {
            return "";
        }
        return CharSequenceUtil.subPre(CharSequenceUtil.nullToEmpty(text), maxLength);
    }

    /**
     * 截断异常/失败信息后写库：先把换行、回车、制表符压缩为单个空格并去除首尾空白，再按最大长度截断
     * <p>
     * MyBatis 的 SQLException 文本包含大量换行与缩进，直接截断会浪费列空间且难以阅读，
     * 因此在截断前统一压缩空白。
     *
     * @param message   原始异常信息，null 视为空串
     * @param maxLength 最大长度（对应 fail_reason 等列长度），非正数时返回空串
     * @return 压缩空白并截断后的文本
     */
    public static String truncateMessage(String message, int maxLength) {
        if (message == null || maxLength <= 0) {
            return "";
        }
        String normalized = StrUtil.trim(BLANK_PATTERN.matcher(message).replaceAll(" "));
        return truncateForDb(normalized, maxLength);
    }
}
