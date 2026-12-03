---
name: sql-explain-analyze
description: 对MySQL SELECT语句执行EXPLAIN分析，调用本地SpringBoot接口 http://localhost:8010/api/agent/sql/explain，拿到执行计划，识别全表扫描、filesort、临时表等性能风险；仅支持SELECT，禁止DDL/DML
---
# SQL Explain 分析 Skill
## 触发时机
用户需要分析MySQL SQL性能、查看执行计划、排查索引问题时，自动启用本skill。

## 入参
- sql：待分析的SELECT SQL字符串

## 执行步骤
1. 校验输入sql，只允许SELECT语句；如果是UPDATE/DELETE/ALTER/DROP/TRUNCATE等高危语句，直接拒绝并提示。
2. 使用HTTP POST请求，调用本地接口：`http://localhost:8010/api/agent/sql/explain`
   - Header：`Content-Type: application/json`
   - 请求body：`{"sql": "{{sql}}"}`
3. 等待接口返回JSON结果，接口会返回：success、plan（explain原始行）、warnings（风险列表）
4. 解读返回结果：
   - 重点标记 type=ALL、key=null、Using filesort、Using temporary
   - 输出原始执行计划 + 风险说明 + 优化建议
5. 禁止直接生成ALTER、CREATE INDEX等DDL语句，只给分析建议。

## 约束规则
- 目标接口依赖：本地IDEA启动SpringBoot，监听 8010，`POST /api/agent/sql/explain`
- 本skill**只做explain，不会真实执行用户的业务SQL**
- 接口不通、连接超时的时候，提示：请检查本地Java服务是否启动在8010端口