package com.kltb.accounting.core.domain.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonValue;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 本地消息消费状态。
 * <p>
 * 与投递状态 {@link MessageStatusEnum} 分离。新消息必须显式写 PENDING(0)，
 * 数据库默认值 UNKNOWN(9) 只表示存量或旧代码未赋值。
 */
@Getter
@RequiredArgsConstructor
public enum ConsumeStatusEnum {

    PENDING(0, "待确认"),
    CONFIRMED(1, "已确认成功"),
    FAILED(2, "消费失败"),
    CANCELLED(3, "已取消"),
    UNKNOWN(9, "存量未知");

    @EnumValue
    @JsonValue
    private final Integer code;

    private final String desc;
}
