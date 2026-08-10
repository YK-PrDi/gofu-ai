package com.gofu.cloud.service.lytext;

import com.gofu.shared.context.SkuItem;
import com.gofu.shared.context.SkuPlan;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * flattenPlans 拍平逻辑单测（M6 补链）。纯数据变换，不依赖 LLM/网络。
 * 构造一个仿真 LLM 结果（mainItems×models 二维），验证笛卡尔积展开、itemCode 拼接、accParts 结构。
 */
class LyTextServiceFlattenTest {

    private final LyTextService svc = new LyTextService(null, null);

    @Test
    void flatten_cartesianProduct_and_itemCode() {
        // 仿真 LLM 产出：1 个方案，2 主件 × 2 型号（单品 + 带2配件）
        Map<String, Object> llm = Map.of("plans", List.of(Map.of(
            "planName", "官方标配版",
            "description", "走量款",
            "mainItems", List.of(
                Map.of("itemCode", "GF-099-银", "specName", "银色花洒"),
                Map.of("itemCode", "GF-099-金", "specName", "金色花洒")
            ),
            "models", List.of(
                Map.of("specName", "单品", "components", List.of()),
                Map.of("specName", "增压套装", "components", List.of(
                    Map.of("itemCode", "052底座", "qty", 1),
                    Map.of("itemCode", "088滤芯", "qty", 5)
                ))
            )
        )));

        List<SkuPlan> plans = svc.flattenPlans(llm);

        assertEquals(1, plans.size());
        SkuPlan p = plans.get(0);
        assertEquals("官方标配版", p.getPlanName());
        // 2 主件 × 2 型号 = 4 条
        assertEquals(4, p.getItems().size());

        // 第一条：银色 × 单品，itemCode 无配件后缀，accParts 空
        SkuItem first = p.getItems().get(0);
        assertEquals("银色花洒", first.getSpec1());
        assertEquals("单品", first.getSpec2());
        assertEquals("银色花洒-单品", first.getSkuDisplayName());
        assertEquals("GF-099-银", first.getItemCode());
        assertTrue(first.getAccParts().isEmpty());
        assertEquals(0.0, first.getGroupPrice(), 0.001);  // 价格留 0

        // 第二条：银色 × 增压套装，itemCode 带 +配件*N，accParts 2 项结构化
        SkuItem second = p.getItems().get(1);
        assertEquals("GF-099-银+052底座*1+088滤芯*5", second.getItemCode());
        assertEquals(2, second.getAccParts().size());
        assertEquals("088滤芯", second.getAccParts().get(1).getCode());
        assertEquals(5, second.getAccParts().get(1).getQty());
    }

    @Test
    void flatten_emptyModels_fallbackToSingle() {
        // 型号缺省时兜底"单品"，主件仍展开一行
        Map<String, Object> llm = Map.of("plans", List.of(Map.of(
            "planName", "极简",
            "mainItems", List.of(Map.of("itemCode", "GF-1", "specName", "白色")),
            "models", List.of()
        )));
        List<SkuPlan> plans = svc.flattenPlans(llm);
        assertEquals(1, plans.get(0).getItems().size());
        assertEquals("单品", plans.get(0).getItems().get(0).getSpec2());
    }

    @Test
    void flatten_nullAndEmpty_safe() {
        assertTrue(svc.flattenPlans(null).isEmpty());
        assertTrue(svc.flattenPlans(Map.of()).isEmpty());
        assertTrue(svc.flattenPlans(Map.of("plans", "not-a-list")).isEmpty());
    }

    @Test
    void flatten_M21_跨主件混装拦截_二层三层不混装() {
        // 主件清单：二层锅盖架 + 三层锅盖架。LLM 幻觉把三层的码塞进了二层型号的 components(应被拦截)。
        Map<String, Object> llm = Map.of(
            "plans", List.of(Map.of(
                "planName", "混装测试",
                "mainItems", List.of(
                    Map.of("itemCode", "GF-二层锅盖架", "specName", "二层锅盖架"),
                    Map.of("itemCode", "GF-三层锅盖架", "specName", "三层锅盖架")
                ),
                "models", List.of(
                    Map.of("specName", "三件装", "mainQty", 3, "components", List.of(
                        Map.of("itemCode", "GF-三层锅盖架", "qty", 1)   // 跨主件混装：三层的码混进了(将应用到)二层的型号
                    ))
                )
            )),
            "__mainCodes", List.of("GF-二层锅盖架", "GF-三层锅盖架"),
            "__allCodes", List.of("GF-二层锅盖架", "GF-三层锅盖架"),
            "__codeNames", Map.of("GF-二层锅盖架", "二层锅盖架", "GF-三层锅盖架", "三层锅盖架"),
            "__category", "家装主材>厨房>厨房挂件>锅盖架"
        );
        List<SkuPlan> plans = svc.flattenPlans(llm);
        List<SkuItem> items = plans.get(0).getItems();
        assertEquals(2, items.size());   // 2主件 × 1型号

        SkuItem erLayer = items.get(0);   // 二层
        assertEquals("二层锅盖架", erLayer.getSpec1());
        assertTrue(erLayer.getAccParts().isEmpty(), "三层的码不该混进二层型号的 accParts");
        assertEquals("GF-二层锅盖架", erLayer.getItemCode(), "itemCode 不该拼上三层的码");

        SkuItem sanLayer = items.get(1);   // 三层：自己的码等于 mainCode，不应被当成"别的主件"拦截
        assertEquals("三层锅盖架", sanLayer.getSpec1());
        assertEquals(1, sanLayer.getAccParts().size(), "三层型号自己带自己的码是合法的(mainCode==ccode不拦截)");
    }

    @Test
    void flatten_08_09_幻觉配件拦截_编造码不在真实清单里() {
        // 08.09 实测复现：某锅盖架方案 LLM 编了个"S型挂钩"配件塞进型号 components，
        // 快麦真实配件清单里查无此码。correctCode 对不构成前缀关系的编造码无法校正，
        // 此前代码原样放行——现要求：校正后仍不在 __allCodes 里就直接跳过，不进 accParts/itemCode。
        Map<String, Object> llm = Map.of(
            "plans", List.of(Map.of(
                "planName", "幻觉配件测试",
                "mainItems", List.of(Map.of("itemCode", "GF-三层锅盖架", "specName", "三层大容量锅盖架")),
                "models", List.of(
                    Map.of("specName", "标准款", "mainQty", 1, "components", List.of()),
                    Map.of("specName", "+3个S型挂钩", "mainQty", 1, "components", List.of(
                        Map.of("itemCode", "GF-S型挂钩", "qty", 3)   // 幻觉：真实配件清单里没有这个码
                    ))
                )
            )),
            "__mainCodes", List.of("GF-三层锅盖架"),
            "__allCodes", List.of("GF-三层锅盖架"),   // 真实配件清单为空(只有主件自己)，不含"GF-S型挂钩"
            "__codeNames", Map.of("GF-三层锅盖架", "三层大容量锅盖架"),
            "__category", "家装主材>厨房>厨房挂件>锅盖架"
        );
        List<SkuPlan> plans = svc.flattenPlans(llm);
        List<SkuItem> items = plans.get(0).getItems();
        assertEquals(2, items.size());

        SkuItem standard = items.get(0);
        assertTrue(standard.getAccParts().isEmpty());
        assertEquals("GF-三层锅盖架", standard.getItemCode());

        SkuItem withHook = items.get(1);   // "+3个S型挂钩"型号：配件应被拦掉，只剩主件码
        assertTrue(withHook.getAccParts().isEmpty(), "编造的「S型挂钩」不在真实配件清单里，应被拦截跳过");
        assertEquals("GF-三层锅盖架", withHook.getItemCode(), "itemCode 不该拼上编造的配件码");
    }

    @Test
    void flatten_M21_挂钩类mainQty强制clamp到1() {
        Map<String, Object> llm = Map.of(
            "plans", List.of(Map.of(
                "planName", "挂钩测试",
                "mainItems", List.of(Map.of("itemCode", "GF-挂钩-30CM", "specName", "30cm挂钩")),
                "models", List.of(Map.of("specName", "三件装", "mainQty", 3, "components", List.of()))
            )),
            "__mainCodes", List.of("GF-挂钩-30CM"),
            "__allCodes", List.of("GF-挂钩-30CM"),
            "__codeNames", Map.of("GF-挂钩-30CM", "30cm挂钩"),
            "__category", "家装主材>厨房>厨房挂件>挂钩"
        );
        List<SkuPlan> plans = svc.flattenPlans(llm);
        assertEquals(1, plans.get(0).getItems().get(0).getMainQty(), "挂钩类 mainQty 无论LLM给多少都强制clamp到1");
    }

    @Test
    void flatten_M21_架类mainQty超3clamp到3() {
        Map<String, Object> llm = Map.of(
            "plans", List.of(Map.of(
                "planName", "架类测试",
                "mainItems", List.of(Map.of("itemCode", "GF-三层锅盖架", "specName", "三层锅盖架")),
                "models", List.of(Map.of("specName", "五件装", "mainQty", 5, "components", List.of()))
            )),
            "__mainCodes", List.of("GF-三层锅盖架"),
            "__allCodes", List.of("GF-三层锅盖架"),
            "__codeNames", Map.of("GF-三层锅盖架", "三层锅盖架"),
            "__category", "家装主材>厨房>厨房挂件>锅盖架"
        );
        List<SkuPlan> plans = svc.flattenPlans(llm);
        assertEquals(3, plans.get(0).getItems().get(0).getMainQty(), "架类 mainQty 超过3要clamp到3");
    }

    @Test
    void flatten_M21_花洒类mainQty不受clamp限制() {
        Map<String, Object> llm = Map.of(
            "plans", List.of(Map.of(
                "planName", "花洒测试",
                "mainItems", List.of(Map.of("itemCode", "GF-099-银", "specName", "银色花洒")),
                "models", List.of(Map.of("specName", "五件装", "mainQty", 5, "components", List.of()))
            )),
            "__mainCodes", List.of("GF-099-银"),
            "__allCodes", List.of("GF-099-银"),
            "__codeNames", Map.of("GF-099-银", "银色花洒"),
            "__category", "家装主材>卫浴用品>花洒"
        );
        List<SkuPlan> plans = svc.flattenPlans(llm);
        assertEquals(5, plans.get(0).getItems().get(0).getMainQty(), "花洒类不受此次架类/挂钩类clamp约束");
    }

    @org.junit.jupiter.api.Test
    void isHookCategory_挂钩类判定不与其它架类叶子冲突() {
        assertTrue(LyTextService.isHookCategory("家装主材>厨房>厨房挂件>挂钩"));
        assertTrue(LyTextService.isHookCategory("家装主材>厨房>厨房挂件>支架挂钩"));
        assertFalse(LyTextService.isHookCategory("家装主材>厨房>厨房挂件>锅盖架"), "锅盖架不该被误判成挂钩类");
        assertFalse(LyTextService.isHookCategory("家装主材>厨房>厨房挂件>置物架"));
        assertFalse(LyTextService.isHookCategory(""));
        assertFalse(LyTextService.isHookCategory(null));
    }

    @Test
    void flatten_M20_correctCode_规格不符拒绝校正() {
        // LLM 把 itemCode 截断成 "GF-088"，真码库里唯一前缀命中 "GF-088-灰白拼色套装"——
        // 但该码对应的 ERP 名称跟 LLM 给的 specName「金色简约款」完全不吻合(colour不同)，应拒绝校正、保留原码。
        Map<String, Object> llm = Map.of(
            "plans", List.of(Map.of(
                "planName", "M20测试",
                "mainItems", List.of(Map.of("itemCode", "GF-088", "specName", "金色简约款")),
                "models", List.of(Map.of("specName", "单品", "components", List.of()))
            )),
            "__mainCodes", List.of("GF-088-灰白拼色套装"),
            "__allCodes", List.of("GF-088-灰白拼色套装"),
            "__codeNames", Map.of("GF-088-灰白拼色套装", "灰白拼色套装"),
            "__category", "家装主材>卫浴用品>花洒"
        );
        List<SkuPlan> plans = svc.flattenPlans(llm);
        assertEquals("GF-088", plans.get(0).getItems().get(0).getItemCode(),
            "规格名称与唯一前缀候选的ERP名称不符，应拒绝校正、保留LLM原码");
    }

    @Test
    void flatten_M20_correctCode_规格吻合接受校正() {
        // 同样是截断成 "GF-088" 唯一前缀命中，但这次候选码的 ERP 名称与 specName「金色简约款」吻合，应接受校正。
        Map<String, Object> llm = Map.of(
            "plans", List.of(Map.of(
                "planName", "M20测试",
                "mainItems", List.of(Map.of("itemCode", "GF-088", "specName", "金色简约款")),
                "models", List.of(Map.of("specName", "单品", "components", List.of()))
            )),
            "__mainCodes", List.of("GF-088-金色简约2024新款套装"),
            "__allCodes", List.of("GF-088-金色简约2024新款套装"),
            "__codeNames", Map.of("GF-088-金色简约2024新款套装", "金色简约2024新款套装"),
            "__category", "家装主材>卫浴用品>花洒"
        );
        List<SkuPlan> plans = svc.flattenPlans(llm);
        assertEquals("GF-088-金色简约2024新款套装", plans.get(0).getItems().get(0).getItemCode(),
            "规格名称与唯一前缀候选的ERP名称吻合，应接受校正");
    }

    @Test
    void flatten_mainQty_多件档取值_缺省与非法回退1() {
        // 型号带 mainQty=3(三件装)、一个不带(默认1)、一个非法(回退1)
        Map<String, Object> llm = Map.of("plans", List.of(Map.of(
            "planName", "数量档位测试款",
            "mainItems", List.of(Map.of("itemCode", "GF-挂钩", "specName", "红色挂钩")),
            "models", List.of(
                Map.of("specName", "单品", "components", List.of()),                       // 无 mainQty → 1
                Map.of("specName", "三件装", "mainQty", 3, "components", List.of()),        // mainQty=3
                Map.of("specName", "乱值", "mainQty", "x", "components", List.of()),        // 非法 → 1
                Map.of("specName", "零值", "mainQty", 0, "components", List.of())           // 0 → 回退 1
            )
        )));
        List<SkuPlan> plans = svc.flattenPlans(llm);
        List<SkuItem> items = plans.get(0).getItems();
        assertEquals(4, items.size());
        assertEquals(1, items.get(0).getMainQty(), "无 mainQty 默认 1");
        assertEquals(3, items.get(1).getMainQty(), "三件装取 3");
        assertEquals(1, items.get(2).getMainQty(), "非法值回退 1");
        assertEquals(1, items.get(3).getMainQty(), "0 回退 1(Math.max)");
    }
}
