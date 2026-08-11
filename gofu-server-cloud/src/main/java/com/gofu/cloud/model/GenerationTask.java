package com.gofu.cloud.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

public class GenerationTask {

    private final String id;
    /** pending / running / done / stopped / error */
    private volatile String status = "pending";
    // M14：并发生图下多线程递增，用 AtomicInteger 保证不丢增量（原 volatile int++ 非原子）。
    private final AtomicInteger progress = new AtomicInteger(0);
    // 07.31：progress 只反映"已尝试(成功+失败)张数"，跟"真的出了几张图"脱钩——欠费/超时导致全部失败时，
    // progress 仍会跑到接近 total，前端进度条显示98%但实际0张出图。加这个字段单独统计成功数，供前端展示"真实进度"。
    private final AtomicInteger successCount = new AtomicInteger(0);
    private volatile int total;
    private volatile boolean cancelled = false;
    private volatile String currentProduct = "";
    private final List<Map<String, Object>> results = new CopyOnWriteArrayList<>();
    private final long createdAt = System.currentTimeMillis();
    // M21：SKU图换主体抽卡的候选池，任务级、不落库(不进 ProductContext)——按 sizeKey 分组，每组预分配
    // 固定长度数组、逐张按 idx 写入，跟 ProductContext.visual 里的槽位流式写入是同一思路，只是生命周期
    // 绑定这个临时任务，任务过期候选池自然随之丢弃，不占用持久化结构。
    private final Map<String, String[]> extraSlots = new ConcurrentHashMap<>();

    public GenerationTask(String id, int total) {
        this.id = id;
        this.total = total;
    }

    public String getId() { return id; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public int getProgress() { return progress.get(); }
    public void incrementProgress() { this.progress.incrementAndGet(); }
    public int getSuccessCount() { return successCount.get(); }
    public void incrementSuccess() { this.successCount.incrementAndGet(); }
    public int getTotal() { return total; }
    /** 8c 交叉并行:SKU 数要等布局完成才知道,进度总数运行中追加(单线程 layout 回调调,volatile 够用)。 */
    public void addTotal(int delta) { this.total += delta; }
    public boolean isCancelled() { return cancelled; }
    public void cancel() { this.cancelled = true; }
    public String getCurrentProduct() { return currentProduct; }
    public void setCurrentProduct(String p) { this.currentProduct = p; }
    public List<Map<String, Object>> getResults() { return results; }
    public void addResult(Map<String, Object> r) { results.add(r); }
    public long getCreatedAt() { return createdAt; }

    /** M21：为某个 sizeKey 预分配 count 个 null 槽(候选池初始化)，逐张生成完成后按 idx 写入。 */
    public void initExtraSlot(String sizeKey, int count) {
        extraSlots.put(sizeKey, new String[count]);
    }

    /** M21：候选池某 sizeKey 的第 idx 张写入完成的图 key(线程安全，多个 sizeKey 并发写互不影响)。 */
    public void setExtraSlot(String sizeKey, int idx, String key) {
        String[] arr = extraSlots.get(sizeKey);
        if (arr != null && idx >= 0 && idx < arr.length) arr[idx] = key;
    }

    /**
     * 08.11：在预分配长度之外**追加**一张（补生用）。数组定长，setExtraSlot 越界会静默丢弃，
     * 故这里扩容一格再写——某张参考图分到的份额全部失败时，用它把补生出来的图塞进候选池。
     */
    public synchronized void appendExtraSlot(String sizeKey, String key) {
        String[] arr = extraSlots.get(sizeKey);
        if (arr == null) { extraSlots.put(sizeKey, new String[]{key}); return; }
        String[] grown = java.util.Arrays.copyOf(arr, arr.length + 1);
        grown[arr.length] = key;
        extraSlots.put(sizeKey, grown);
    }

    /** M21：候选池快照(sizeKey → 已出的候选图key列表，跳过未出的null槽)，供前端轮询逐张展示。 */
    public Map<String, List<String>> getExtraSlotsSnapshot() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, String[]> e : extraSlots.entrySet()) {
            List<String> keys = new ArrayList<>();
            for (String k : e.getValue()) if (k != null) keys.add(k);
            out.put(e.getKey(), keys);
        }
        return out;
    }

    /** M21：某 sizeKey 已出的候选张数(跳过未出的null槛)，收尾统计成功数用。 */
    public int countExtraSlotFilled(String sizeKey) {
        String[] arr = extraSlots.get(sizeKey);
        if (arr == null) return 0;
        int c = 0;
        for (String k : arr) if (k != null) c++;
        return c;
    }
}
