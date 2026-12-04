/** 任务输入规则：约束身份、草稿参数和明确同意，路由模型不能凭标签生成下单授权。 */
package com.fancy.taxiagent.agentbase.task;

import com.fancy.taxiagent.agentbase.execution.MailboxException;
import com.fancy.taxiagent.domain.enums.OrderInfoEnum;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;

public final class TaskRules {
    public static final Set<String> INPUT_FIELDS = Set.of("VEHICLE_TYPE", "IS_RESERVATION", "IS_EXPEDITED",
            "SCHEDULED_TIME", "START_ADDRESS", "START_LAT", "START_LNG", "END_ADDRESS", "END_LAT", "END_LNG");
    public static final Set<String> QUOTE_FIELDS = Set.of("EST_PRICE", "EST_DISTANCE_KM", "EST_TIME", "MONGO_TRACE_ID",
            "PRICE_RADIO", "MILEAGE_FEE", "LONG_DISTANCE_SURCHARGE", "TIME_FEE", "EXPEDITED_FEE");
    public static final Set<String> FLAGS = Set.of("ReadyforRoute", "ReadyforConfirm", "ReadyForCreate");
    private static final Set<String> APPROVALS = Set.of("确认", "确认下单", "确认这单", "确认创建订单", "确认订单",
            "确认叫车", "同意下单", "确认参数无误", "参数无误", "确认无误", "确认无误直接下单", "我确认下单", "就按这个下单");
    private TaskRules() {}

    /** 账号与各身份都在数据库绑定之前完成类型、长度和范围校验。 */
    public static void identity(String userId, String chatId, String taskId) {
        if (userId == null || !userId.matches("[0-9]{1,19}") || chatId == null || !chatId.matches("[A-Za-z0-9_-]{1,36}")
                || taskId != null && !taskId.matches("[A-Za-z0-9_-]{1,36}"))
            throw new MailboxException("用户、会话或任务身份非法。");
        try { if (Long.parseLong(userId) <= 0) throw new NumberFormatException(); }
        catch (NumberFormatException invalid) { throw new MailboxException("用户身份超出允许范围。"); }
    }

    /** 有效报价身份仍需明确的同意原话；“好的”和条件句不会自动授权创建。 */
    public static boolean approval(String text) {
        return text != null && text.length() <= 64 && APPROVALS.contains(text.replaceAll("[\\s，。!！]+", ""));
    }

    /** 草稿取消必须是当前用户的明确指令，规则问句和条件句不执行取消。 */
    public static boolean cancellation(String text) {
        if (text == null || text.length() > 128 || text.matches(".*(如果|假如|是否|能否|能不能|怎么|规则|[?？]).*")) return false;
        return text.matches(".*(取消.{0,8}(叫车|草稿|这次|当前)|不下单了|不叫车了|算了不下单).*")
                || Set.of("取消", "取消草稿", "取消这次").contains(text.trim());
    }

    /** 明确反馈入口使用原话决定确认或修改，禁止仅采用前端意图提示。 */
    public static TaskAction feedbackAction(String text) {
        if (approval(text)) return TaskAction.CONFIRM;
        if (cancellation(text)) return TaskAction.CANCEL;
        return TaskAction.UPDATE;
    }

    /** 模型只能保存用户输入槽位，不能通过参数工具设置估价、路径或创建标记。 */
    public static void inputField(OrderInfoEnum field, String value) {
        if (field == null || !INPUT_FIELDS.contains(field.name())) throw new MailboxException("该订单字段由业务工具计算，不能直接设置。");
        if (value == null || value.isBlank() || value.length() > 1024) throw new MailboxException("订单参数不能为空或超过长度限制。");
        switch (field) {
            case VEHICLE_TYPE -> { if (!Set.of("1", "2", "3").contains(value)) throw new MailboxException("车型参数非法。"); }
            case IS_RESERVATION, IS_EXPEDITED -> { if (!Set.of("0", "1").contains(value)) throw new MailboxException("订单布尔参数非法。"); }
            case START_LAT, END_LAT, START_LNG, END_LNG -> {
                try {
                    if (!value.matches("[-+]?[0-9]{1,3}(\\.[0-9]{1,12})?")) throw new NumberFormatException();
                    BigDecimal coordinate = new BigDecimal(value);
                    BigDecimal bound = BigDecimal.valueOf(field == OrderInfoEnum.START_LAT || field == OrderInfoEnum.END_LAT ? 90 : 180);
                    if (coordinate.abs().compareTo(bound) > 0) throw new NumberFormatException();
                } catch (NumberFormatException invalid) { throw new MailboxException("订单经纬度参数非法。"); }
            }
            case SCHEDULED_TIME -> {
                try { LocalDateTime.parse(value, DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT)); }
                catch (java.time.DateTimeException invalid) { throw new MailboxException("预约时间格式非法。"); }
            }
            default -> { }
        }
    }

    /** 内部任务状态也受固定字段与单项长度约束，避免任意 JSON 进入上下文。 */
    public static void state(Map<String, String> fields) {
        if (fields == null || fields.size() > 32) throw new MailboxException("订单状态字段过多。");
        fields.forEach((key, value) -> {
            if (!(INPUT_FIELDS.contains(key) || QUOTE_FIELDS.contains(key) || FLAGS.contains(key))
                    || value == null || value.isBlank() || value.length() > 1024) throw new MailboxException("订单状态字段非法。");
            if (INPUT_FIELDS.contains(key)) inputField(OrderInfoEnum.valueOf(key), value);
            else if (FLAGS.contains(key) && !Set.of("true", "false").contains(value))
                throw new MailboxException("订单准备标记非法。");
            else if (QUOTE_FIELDS.contains(key) && !key.equals("MONGO_TRACE_ID")
                    && !value.matches("[0-9]{1,18}(\\.[0-9]{1,12})?"))
                throw new MailboxException("路线或价格数值非法。");
        });
    }

    /** 旧路径引用只供下次重算清理，报价及准备标记失效后不能用它直接创建订单。 */
    public static void invalidateQuote(Map<String, String> state) {
        state.keySet().removeIf(key -> QUOTE_FIELDS.contains(key) && !key.equals("MONGO_TRACE_ID") || FLAGS.contains(key));
    }
}
