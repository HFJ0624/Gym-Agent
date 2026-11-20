package com.sau.gym.admin.agent.tool.registry;

import com.sau.gym.admin.agent.tool.executor.AgentToolExecuteContext;
import com.sau.gym.admin.agent.tool.executor.AgentToolExecuteResult;
import com.sau.gym.admin.agent.tool.executor.GymAgentToolExecutor;
import com.sau.gym.admin.enums.AgentIntent;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.*;

/**
 * 作者:hfj
 * 功能:Gym Agent 工具注册器
 * 作用:
 * 系统启动时自动收集所有实现 GymAgentToolExecutor 的工具执行器，
 * 并按照 toolCode 注册到 Map 中。
 * 日期: 2026/5/27 15:31
 */
@Component
public class GymAgentToolRegistry {

    /**
     * Spring 自动注入所有 GymAgentToolExecutor 实现类。
     */
    private final List<GymAgentToolExecutor> executors;

    /**
     * 工具执行器 Map。
     * key:
     * toolCode，例如 ask_gym_knowledge
     * value:
     * 具体工具执行器
     */
    private final Map<String, GymAgentToolExecutor> executorMap = new LinkedHashMap<>();

    /**
     * 工具元信息 Map。
     * key:
     * toolCode
     * value:
     * 工具元信息
     */
    private final Map<String, AgentToolInfo> toolInfoMap = new LinkedHashMap<>();

    public GymAgentToolRegistry(List<GymAgentToolExecutor> executors) {
        this.executors = executors == null ? Collections.emptyList() : executors;
    }

    /**
     * Spring Bean 初始化完成后自动执行。
     * 作用:把所有 Executor 注册到 executorMap 和 toolInfoMap。
     */
    @PostConstruct
    public void init() {
        for (GymAgentToolExecutor executor : executors) {
            register(executor);
        }
    }

    /**
     * 注册单个工具执行器。
     *
     * @param executor 工具执行器
     */
    private void register(GymAgentToolExecutor executor) {

        //1. 空对象直接忽略。
        if (executor == null) {
            return;
        }

        // 2. toolCode 不能为空。
        String toolCode = executor.toolCode();

        if (!StringUtils.hasText(toolCode)) {
            throw new IllegalStateException(
                    "Agent 工具注册失败：toolCode 不能为空，工具类="
                            + executor.getClass().getName()
            );
        }

        //3. toolCode 不能重复。
        if (executorMap.containsKey(toolCode)) {
            GymAgentToolExecutor exists = executorMap.get(toolCode);

            throw new IllegalStateException(
                    "Agent 工具注册失败：toolCode 重复，toolCode="
                            + toolCode
                            + "，已存在工具="
                            + exists.getClass().getName()
                            + "，重复工具="
                            + executor.getClass().getName()
            );
        }

        //4. 注册工具执行器。
        executorMap.put(toolCode, executor);

        //5. 构造并注册工具元信息。
        toolInfoMap.put(toolCode, buildToolInfo(executor));
    }

    /**
     * 根据 Executor 构造工具元信息。
     */
    private AgentToolInfo buildToolInfo(GymAgentToolExecutor executor) {
        AgentToolInfo info = new AgentToolInfo();

        info.setToolCode(executor.toolCode());
        info.setToolName(executor.toolName());
        info.setDescription(executor.description());
        info.setRiskLevel(
                executor.riskLevel() == null ? null : executor.riskLevel().name()
        );
        info.setNeedLogin(executor.needLogin());
        info.setNeedConfirm(executor.needConfirm());
        info.setRateLimitSeconds(executor.rateLimitSeconds());
        info.setEnabled(true);

        if (executor.paramDefinitions() != null) {
            info.setParamDefinitions(executor.paramDefinitions());
        }

        return info;
    }

    /**
     * 根据工具编码获取工具执行器。
     *
     * @param toolCode 工具编码
     * @return 工具执行器，不存在则返回 null
     */
    public GymAgentToolExecutor getExecutor(String toolCode) {
        if (!StringUtils.hasText(toolCode)) {
            return null;
        }

        return executorMap.get(toolCode);
    }

    /**
     * 根据工具编码获取工具元信息。
     *
     * @param toolCode 工具编码
     * @return 工具元信息，不存在则返回 null
     */
    public AgentToolInfo getToolInfo(String toolCode) {
        if (!StringUtils.hasText(toolCode)) {
            return null;
        }

        return toolInfoMap.get(toolCode);
    }

    /**
     * 判断某个工具是否存在。
     */
    public boolean containsTool(String toolCode) {
        return StringUtils.hasText(toolCode) && executorMap.containsKey(toolCode);
    }

    /**
     * 获取所有工具元信息。
     *
     * @return 工具列表
     */
    public List<AgentToolInfo> listTools() {
        List<AgentToolInfo> list = new ArrayList<>(toolInfoMap.values());

        //按工具编码排序，保证返回顺序稳定。
        list.sort(Comparator.comparing(AgentToolInfo::getToolCode));

        return list;
    }

    /**
     * 执行指定工具。
     *
     * @param toolCode 工具编码
     * @param context 工具执行上下文
     * @return 工具执行结果
     */
    public AgentToolExecuteResult execute(String toolCode, AgentToolExecuteContext context) {

        //1. 工具编码为空，直接返回参数错误。
        if (!StringUtils.hasText(toolCode)) {
            return AgentToolExecuteResult.paramError(
                    "工具编码不能为空。",
                    "toolCode is blank"
            );
        }

        //2. 根据 toolCode 查找执行器。
        GymAgentToolExecutor executor = getExecutor(toolCode);

        //3. 工具不存在，返回失败。
        if (executor == null) {
            return AgentToolExecuteResult.failed(
                    "未找到可用工具：" + toolCode,
                    "Tool executor not found, toolCode=" + toolCode
            );
        }

        //4. 调用工具执行器。风控、限流、参数校验、异常捕获已经在 AbstractGymAgentToolExecutor 中统一处理。
        return executor.execute(context);
    }

}
