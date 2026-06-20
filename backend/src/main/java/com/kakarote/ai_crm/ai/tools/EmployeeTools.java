package com.kakarote.ai_crm.ai.tools;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.kakarote.ai_crm.ai.context.AiContextHolder;
import com.kakarote.ai_crm.ai.state.EmployeeImportRow;
import com.kakarote.ai_crm.ai.state.PendingEmployeeImportStore;
import com.kakarote.ai_crm.ai.tools.support.AiToolPermission;
import com.kakarote.ai_crm.common.enums.EmployeeStatusEnum;
import com.kakarote.ai_crm.entity.BO.UserAddBO;
import com.kakarote.ai_crm.entity.PO.ManagerDept;
import com.kakarote.ai_crm.entity.PO.ManagerUser;
import com.kakarote.ai_crm.service.IManagerDeptService;
import com.kakarote.ai_crm.service.ManageUserService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 通讯录员工批量导入 AI Tool。
 * 用户在通讯录对话上传名单 → 模型识别后调用 previewEmployeeImport 预览，
 * 用户确认后调用 confirmEmployeeImport 落库；放弃则 cancelEmployeeImport。
 */
@Slf4j
@Component
public class EmployeeTools {

    private static final String DEFAULT_PASSWORD = "123456";

    @Autowired
    private ManageUserService manageUserService;

    @Autowired
    private IManagerDeptService deptService;

    @Autowired
    private PendingEmployeeImportStore pendingEmployeeImportStore;

    @Tool(description = "预览批量导入的员工名单。当用户上传了包含多名员工信息的文件（表格、文档、图片等）并希望批量添加到通讯录时调用。"
            + "参数 employeesJson 是从文件中识别出的员工 JSON 数组字符串，每个元素字段："
            + "realname(姓名,必填)、username(登录用户名,必填)、password(可选,留空默认123456)、"
            + "post(职位,可选)、deptName(部门名称,可选)、mobile(手机,可选)、email(邮箱,可选)、"
            + "employeeStatus(员工状态:在职/离职/停用,可选,默认在职)。"
            + "本工具只做解析、校验、查重并暂存草稿，不会真正建号；返回预览结果后请向用户展示并询问是否确认导入。")
    @AiToolPermission(value = "user:create", action = "预览批量导入员工")
    public String previewEmployeeImport(
            @ToolParam(description = "员工信息 JSON 数组字符串") String employeesJson) {

        Long sessionId = AiContextHolder.getCurrentSessionId();
        if (sessionId == null) {
            return "预览失败：当前会话不存在，无法暂存导入草稿。";
        }
        if (StrUtil.isBlank(employeesJson) || !JSONUtil.isTypeJSONArray(employeesJson)) {
            return "没有识别到有效的员工名单。请确认上传的文件中包含员工信息，或用文字补充。";
        }

        try {
            JSONArray array;
            try {
                array = JSONUtil.parseArray(employeesJson);
            } catch (Exception e) {
                return "员工名单解析失败：" + e.getMessage();
            }
            if (array.isEmpty()) {
                return "没有识别到任何员工记录。";
            }

            // 部门名称 → ID 映射（一次性加载全部部门，与 ManageUserServiceImpl 一致）
            Map<String, Long> deptNameToId = deptService.list().stream()
                    .filter(d -> StrUtil.isNotBlank(d.getDeptName()))
                    .collect(Collectors.toMap(ManagerDept::getDeptName, ManagerDept::getDeptId, (a, b) -> a));

            List<EmployeeImportRow> rows = new ArrayList<>();
            for (int i = 0; i < array.size(); i++) {
                JSONObject obj = array.getJSONObject(i);
                EmployeeImportRow row = new EmployeeImportRow();
                UserAddBO user = row.getUser();

                String realname = StrUtil.trim(obj.getStr("realname"));
                String username = StrUtil.trim(obj.getStr("username"));
                user.setRealname(realname);
                user.setUsername(username);
                user.setPassword(StrUtil.trim(obj.getStr("password")));
                user.setPost(StrUtil.trim(obj.getStr("post")));
                user.setMobile(StrUtil.trim(obj.getStr("mobile")));
                user.setEmail(StrUtil.trim(obj.getStr("email")));
                user.setEmployeeStatus(resolveEmployeeStatus(obj.getStr("employeeStatus")));
                user.setStatus(1);

                String deptName = StrUtil.trim(obj.getStr("deptName"));
                row.setDeptName(deptName);
                if (StrUtil.isNotBlank(deptName)) {
                    Long deptId = deptNameToId.get(deptName);
                    if (deptId != null) {
                        user.setDeptId(deptId);
                    } else {
                        row.setDeptResolved(false);
                    }
                }

                if (StrUtil.isBlank(realname)) {
                    row.getErrors().add("姓名不能为空");
                }
                if (StrUtil.isBlank(username)) {
                    row.getErrors().add("用户名不能为空");
                }
                rows.add(row);
            }

            // 批量查重（username 已存在 → 覆盖更新）
            Set<String> usernames = rows.stream()
                    .map(r -> r.getUser().getUsername())
                    .filter(StrUtil::isNotBlank)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (!usernames.isEmpty()) {
                Map<String, Long> existing = manageUserService.findUsersByUsernames(usernames).stream()
                        .collect(Collectors.toMap(
                                ManagerUser::getUsername,
                                ManagerUser::getUserId,
                                (a, b) -> a));
                for (EmployeeImportRow row : rows) {
                    Long id = existing.get(row.getUser().getUsername());
                    if (id != null && !row.hasError()) {
                        row.setDuplicate(true);
                        row.setExistingUserId(id);
                    }
                }
            }

            pendingEmployeeImportStore.save(sessionId, rows);
            return buildPreview(rows);
        } catch (Exception e) {
            log.error("【Tool调用】previewEmployeeImport 失败: {}", e.getMessage(), e);
            return "员工名单预览失败：" + e.getMessage();
        }
    }

    /** 中文/英文员工状态 → 标准 value。 */
    private String resolveEmployeeStatus(String raw) {
        String v = StrUtil.trim(raw);
        if (StrUtil.isBlank(v)) {
            return EmployeeStatusEnum.ACTIVE.getValue();
        }
        switch (v) {
            case "在职": return EmployeeStatusEnum.ACTIVE.getValue();
            case "离职": return EmployeeStatusEnum.RESIGNED.getValue();
            case "停用": return EmployeeStatusEnum.DISABLED.getValue();
            default: return EmployeeStatusEnum.normalize(v);
        }
    }

    /** 生成给模型转述的预览文本。 */
    private String buildPreview(List<EmployeeImportRow> rows) {
        int total = rows.size();
        int errorCount = (int) rows.stream().filter(EmployeeImportRow::hasError).count();
        int dupCount = (int) rows.stream().filter(r -> !r.hasError() && r.isDuplicate()).count();
        int newCount = total - errorCount - dupCount;

        StringBuilder sb = new StringBuilder();
        sb.append("识别到 ").append(total).append(" 条员工记录：新建 ").append(newCount)
          .append(" 人，覆盖更新 ").append(dupCount).append(" 人，无法导入 ").append(errorCount).append(" 行。\n");
        int idx = 1;
        for (EmployeeImportRow row : rows) {
            UserAddBO u = row.getUser();
            String marker = row.hasError() ? "❌" : (row.isDuplicate() ? "♻️覆盖更新" : "🆕新建");
            sb.append(idx++).append(". ").append(marker)
              .append(" 姓名=").append(StrUtil.blankToDefault(u.getRealname(), "-"))
              .append(" 用户名=").append(StrUtil.blankToDefault(u.getUsername(), "-"));
            if (StrUtil.isNotBlank(row.getDeptName())) {
                sb.append(" 部门=").append(row.getDeptName());
                if (!row.isDeptResolved()) {
                    sb.append("(未匹配到，将留空)");
                }
            }
            sb.append(" 状态=").append(EmployeeStatusEnum.getName(u.getEmployeeStatus()));
            if (row.hasError()) {
                sb.append(" 错误：").append(String.join("、", row.getErrors()));
            }
            sb.append("\n");
        }
        sb.append("\n请向用户展示以上名单并询问是否确认导入。确认后调用 confirmEmployeeImport，放弃则调用 cancelEmployeeImport。"
                + "未填密码的员工将使用默认密码 123456。");
        return sb.toString();
    }
}
