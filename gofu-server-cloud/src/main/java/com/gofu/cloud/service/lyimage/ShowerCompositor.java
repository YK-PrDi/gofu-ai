package com.gofu.cloud.service.lyimage;

import com.gofu.cloud.config.LyImageProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.List;

/**
 * 花洒 SKU 图的 Java 贴图合成层（Graphics2D）。从 ImageGenService 抽出：
 * 左侧/指定区域配件卡、底部通栏、配件排布、抠白底、采样背景色、写 JPG 等。
 * 贴图模板(sticker)与纯AI模板(ai)的后处理都复用这里，避免编排类里堆叠绘图细节。
 */
@Component
public class ShowerCompositor {

    private static final Logger log = LoggerFactory.getLogger(ShowerCompositor.class);

    private final LyImageProperties appProperties;

    /**
     * 合成用中文字体名（ADR-011：云端 Linux 无 Microsoft YaHei，静态探测可用中文字体）。
     * 优先 Windows 的 YaHei；回退 Linux 常见中文字体；最终回退逻辑字体 SansSerif（JVM 保证存在）。
     */
    private static final String CJK_FONT = resolveCjkFont();

    private static String resolveCjkFont() {
        java.util.Set<String> avail = new java.util.HashSet<>(java.util.Arrays.asList(
                java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
        for (String name : new String[]{
                "Microsoft YaHei", "微软雅黑",
                "Noto Sans CJK SC", "Noto Sans SC", "Source Han Sans SC",
                "WenQuanYi Zen Hei", "WenQuanYi Micro Hei", "SimHei", "SimSun", "PingFang SC"}) {
            if (avail.contains(name)) return name;
        }
        return Font.SANS_SERIF; // 逻辑字体兜底，确保不抛异常
    }

    public ShowerCompositor(LyImageProperties appProperties) {
        this.appProperties = appProperties;
    }

    /** 生图输出目录：用户数据目录下 sku-gen/<batch>/ */
    private File outputDir(String batch) {
        File dir = new File(appProperties.getPaths().getUserDataDir(), "sku-gen/" + batch);
        dir.mkdirs();
        return dir;
    }

    /**
     * 花洒专属：AI 只生右侧主件+背景，左侧由本方法用白底图合成贴上。
     * 左中=一张配件卡（底座/软管/滤芯横排同卡内，底条写全部名称）；底部=全宽深色通栏写款式名。
     * 失败抛异常，由调用方降级为纯主图。
     */
    File compositeShowerLeft(File baseImg, List<File> accFiles, List<String> accLabels,
                             int filterCount, String batch, int seq, String skuName, String compDesc, File bgRef, String colorName) throws Exception {
        BufferedImage base = ImageIO.read(baseImg);
        if (base == null) throw new RuntimeException("合成读图失败");
        int W = base.getWidth(), H = base.getHeight();
        Graphics2D g = base.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);

        // 底条/通栏颜色：跟随花洒颜色（colorName）；匹配不到再回退主图背景采样色
        Color bgBase = colorOfShower(colorName, bgRef, base);
        Color banner = darken(bgBase, 0.6);

        // 所有配件合并进一张卡：底座/软管各一格，滤芯按数量重复；底条写全部名称
        java.util.List<File>   showImgs = new java.util.ArrayList<>();
        java.util.List<String> txts     = new java.util.ArrayList<>();
        File filterImg = null;
        for (int i = 0; i < accFiles.size(); i++) {
            String lb = accLabels.get(i);
            if ("滤芯".equals(lb)) { filterImg = accFiles.get(i); }
            else { showImgs.add(accFiles.get(i)); txts.add(accDisplay(accFiles.get(i), lb, 0)); }
        }
        boolean hasFilter = filterImg != null && filterCount > 0;
        if (hasFilter) { for (int i = 0; i < filterCount; i++) showImgs.add(filterImg); txts.add(filterDisplay(filterCount)); }
        boolean hasCard = !showImgs.isEmpty();

        if (hasCard) {
            // 左中一张横向卡（4:3，宽>高），垂直居中，左侧留边、与右侧袋子保持间距
            int cardW = (int)(W * 0.32);
            int cardH = (int)(cardW * 3.0 / 4.0);
            int cardX = (int)(W * 0.06);
            int cardY = (H - cardH) / 2;
            drawAccCard(g, cardX, cardY, cardW, cardH, showImgs, String.join(" / ", txts), 0, banner);
        }

        // 底部全宽深色通栏：固定卖点文案 + 固定字号（不自适应缩放，保证每张图字体大小完全一致）
        String bottomTxt = "多档涡轮增压柔肤花洒";
        {
            int bh = (int)(H * 0.10);
            int by = H - bh;
            g.setColor(darken(bgBase, 0.45));
            g.fillRect(0, by, W, bh);
            drawCenteredText(g, bottomTxt, 0, by, W, bh, 46, Color.WHITE);
        }

        g.dispose();
        return writeJpg(base, batch, seq, skuName);
    }

    /** 固定字号居中绘制（不缩放）：保证同类图文字大小一致。 */
    private void drawCenteredText(Graphics2D g, String text, int x, int y, int w, int h, int fs, Color color) {
        g.setFont(new Font(CJK_FONT, Font.BOLD, fs));
        java.awt.FontMetrics fm = g.getFontMetrics();
        int tx = x + (w - fm.stringWidth(text)) / 2;
        int ty = y + (h - fm.getHeight()) / 2 + fm.getAscent();
        g.setColor(color);
        g.drawString(text, tx, ty);
    }

    /** 颜色按因子加深（f<1 变暗）。 */
    private static Color darken(Color c, double f) {
        return new Color((int)(c.getRed()*f), (int)(c.getGreen()*f), (int)(c.getBlue()*f));
    }

    /**
     * 按花洒颜色名给底栏/色标取一个代表色。命中颜色字即用对应 RGB；
     * 匹配不到则回退到主图背景采样色（bgColor）。用于「底栏颜色跟随花洒颜色」。
     */
    private Color colorOfShower(String colorName, File bgRef, BufferedImage fallback) {
        if (colorName != null) {
            String c = colorName;
            // 先匹配复合/特殊色名，再匹配单字色
            if (c.contains("枪灰") || c.contains("高级灰") || c.contains("灰")) return new Color(90, 92, 96);
            if (c.contains("月光银") || c.contains("银")) return new Color(170, 174, 178);
            if (c.contains("雅黑") || c.contains("黑")) return new Color(40, 41, 43);
            if (c.contains("金")) return new Color(190, 158, 96);
            if (c.contains("白")) return new Color(225, 227, 230);
            if (c.contains("蓝")) return new Color(58, 96, 150);
            if (c.contains("红")) return new Color(165, 60, 56);
            if (c.contains("绿")) return new Color(72, 120, 90);
            if (c.contains("粉")) return new Color(206, 140, 158);
            if (c.contains("紫")) return new Color(110, 84, 140);
            if (c.contains("香槟")) return new Color(196, 174, 130);
        }
        return bgColor(bgRef, fallback);  // 没匹配到颜色名→退回主图背景色
    }

    /**
     * 在 AI 出图上做确定性合成：可选配件卡（region 指定位置）+ 可选底部胶囊通栏。
     * 配件(底座/软管)+滤芯合并进同一张卡：上半区横排展示，下半区底条写「银底座 / n米银色软管 / 滤芯*N」。
     * region 支持 "right-center" / "left-bottom" / "left-mid-bottom" / "center"。bottomBanner=true 时画底部通栏（左 bannerLeft、右 bannerRight）。
     */
    File compositeAccCardAt(File baseImg, String region, List<File> accFiles, List<String> accLabels,
                            int filterCount, boolean bottomBanner, String bannerLeft, String bannerRight,
                            String batch, int seq, String skuName, File bgRef, String colorName) throws Exception {
        java.util.List<File>   items  = new java.util.ArrayList<>();
        java.util.List<String> labels = new java.util.ArrayList<>();
        File filterImg = null;
        for (int i = 0; i < accFiles.size(); i++) {
            if ("滤芯".equals(accLabels.get(i))) filterImg = accFiles.get(i);
            else { items.add(accFiles.get(i)); labels.add(accLabels.get(i)); }
        }
        boolean hasFilter = filterImg != null && filterCount > 0;
        boolean drawCard = !region.isBlank() && (!items.isEmpty() || hasFilter);
        if (!drawCard && !bottomBanner) return baseImg;  // 无事可做

        BufferedImage base = ImageIO.read(baseImg);
        if (base == null) throw new RuntimeException("配件卡合成读图失败");
        int W = base.getWidth(), H = base.getHeight();
        Graphics2D g = base.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);

        // 底条/通栏颜色：跟随花洒颜色（colorName）；匹配不到回退主图背景采样色
        Color bgBase = colorOfShower(colorName, bgRef, base);
        Color banner = darken(bgBase, 0.6);

        if (drawCard) {
            // 横向展示卡（宽 > 高，4:3）；固定尺寸，位置按 region 决定
            int cardW = (int)(W * 0.32);
            int cardH = (int)(cardW * 3.0 / 4.0);
            int cx, cy;
            // 底部通栏占底部约 14%，卡底不超过此线
            int cardBottom = (int)(H * 0.86);
            // 顶部安全线：左上文字带约占顶部 34%，卡顶不低于此线
            int topSafe = (int)(H * 0.34);
            if ("left-bottom".equals(region)) {
                cx = (int)(W * 0.05); cy = cardBottom - cardH;
            } else if ("left-mid-bottom".equals(region)) {
                // 出水模式：配件卡在画面中下部偏右、底部横幅上方（往右挪、可压住主花洒，但不与左侧出水模式卡贴边）
                cx = (int)(W * 0.42); cy = cardBottom - cardH;
            } else if ("center".equals(region)) {
                cx = (W - cardW) / 2; cy = (H - cardH) / 2;
            } else { // right-center：右侧中部偏上、尽量贴右边（避开右下人像、落在顶部文字下方）
                cx = (int)(W * 0.64); cy = (int)(H * 0.30);
            }
            // 仅夹紧位置（不改变卡尺寸）：卡顶不越安全线、卡底不压底部通栏
            if (cy < topSafe) cy = topSafe;
            if (cy + cardH > cardBottom) cy = Math.max(topSafe, cardBottom - cardH);
            java.util.List<String> txts = new java.util.ArrayList<>();
            for (int i = 0; i < items.size(); i++) txts.add(accDisplay(items.get(i), labels.get(i), 0));
            if (hasFilter) txts.add(filterDisplay(filterCount));
            java.util.List<File> drawImgs = new java.util.ArrayList<>(items);
            if (hasFilter) for (int i = 0; i < filterCount; i++) drawImgs.add(filterImg);
            drawAccCard(g, cx, cy, cardW, cardH, drawImgs, String.join(" / ", txts), 0, banner);
        }

        if (bottomBanner) {
            drawBottomBanner(g, base, bgBase, bannerLeft == null ? "" : bannerLeft,
                             bannerRight == null ? "" : bannerRight);
        }

        g.dispose();
        return writeJpg(base, batch, seq, skuName);
    }

    /**
     * 架类多件组合主件框：在 AI 底图右下区贴一张白卡，卡内【按数量摆 N 个真实产品】——
     * 位置够就排成一行或一列，放不下就分行叠放(网格)；再加右上角「×N」红圆角标兜底表达件数。
     * (07.13 测试修正：原来只贴 1 个放大缩略图+角标，用户要求真实呈现 N 个产品。)
     * mainQty<=1 时不贴（单件 SKU 不需要），直接返回原图。
     *
     * @param baseImg  AI 生成的单主件场景底图
     * @param mainImg  主件白底图（抠白底后按数量平铺贴入）
     * @param mainQty  主件数量 N（>1 才画）
     */
    File compositeMainQtyCardAt(File baseImg, File mainImg, int mainQty,
                                String batch, int seq, String skuName) throws Exception {
        if (mainQty <= 1 || mainImg == null || !mainImg.isFile()) return baseImg;
        BufferedImage base = ImageIO.read(baseImg);
        if (base == null) throw new RuntimeException("主件框合成读底图失败");
        BufferedImage prod = whiteToTransparent(ImageIO.read(mainImg));
        if (prod == null) return baseImg;
        // 08.06：裁到产品真实内容 bbox。白底图四周普遍留大片白边，不裁的话下面的
        //   横长/竖长判断看的是**图片**长宽而非**产品**长宽 —— 方形白底图(1024×1024)里
        //   一个竖高的锅盖架会被判成"横长"，选到 cols=1/rows=N 的竖排版式，
        //   每格被压成 150×36 的扁条，竖高产品塞进去必然认不出（用户 08.06 反馈
        //   「×3 角标内图标模糊乱码」，实为版式选错导致的过度压缩，不是渲染失真）。
        prod = cropToContent(prod);

        int W = base.getWidth(), H = base.getHeight();
        Graphics2D g = base.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);

        // 主件框位置（08.03 修 #6：原来放在 W*0.27 / H*0.84-cardH，实测压住了左侧功能小图那一竖列的
        // 文字说明——架类版式左栏 0~26% 正是"功能小图+说明文字"区，卡片贴着它右边缘且偏下，把最下面
        // 那张小图的文字盖掉了。改放**右下角**：架类版式右下通常是场景留白（主体居中偏左/居中，
        // 功能小图在左栏、标题在左上、底部通栏在 90% 以下），右下角是全图最空的地方。
        // 同时把卡片再缩小一档（0.24→0.20），并留出右边距与底边距，不压底部通栏也不出画。
        int cardW = (int)(W * 0.20);
        int cardH = (int)(cardW * 3.0 / 4.0);
        int cx = W - cardW - (int)(W * 0.04);     // 贴右边，留 4% 右边距
        int cy = (int)(H * 0.86) - cardH;         // 卡底落在 86% 线，底部通栏(≥90%)之上
        int arc = (int)(Math.min(cardW, cardH) * 0.10);
        int sh  = (int)(Math.min(cardW, cardH) * 0.025);
        g.setColor(new Color(0, 0, 0, 45));
        g.fillRoundRect(cx + sh, cy + sh, cardW, cardH, arc, arc);
        g.setColor(Color.WHITE);
        g.fillRoundRect(cx, cy, cardW, cardH, arc, arc);
        // 卡内可用区（留 8% 内边距）
        int areaX = cx + (int)(cardW * 0.08), areaY = cy + (int)(cardH * 0.08);
        int areaW = (int)(cardW * 0.84), areaH = (int)(cardH * 0.84);
        // 按数量选网格：够就排一行(横长产品)/一列，多则近似方阵；放不下自然缩小(格内 fit)。
        int n = Math.min(mainQty, 9);   // 上限 9，超过靠角标表达，避免糊成一团
        // 08.06：bbox 近正方(0.9~1.1)时按**竖长**处理。满幅方图（架体撑满整幅、四周无白边可裁，
        //   如 assets/base/ 下的合成底图 2560×2560）过不了 cropToContent，会落回"横长"选到
        //   cols=1/rows=N 的扁条版式，实测缩放比高达 51:1。架类产品几乎都是竖高的，
        //   平局判竖长是更安全的默认；真实快麦白底图普遍带白边，走 bbox 已经正确、不受此分支影响。
        double ar = (double) prod.getWidth() / Math.max(1, prod.getHeight());
        boolean landscape = ar > 1.1;
        int cols, rows;
        if (n <= 3) {
            // 1~3 个：横长产品排一列(上下叠)、竖长产品排一行——让单个产品尽量大
            if (landscape) { cols = 1; rows = n; } else { cols = n; rows = 1; }
        } else {
            cols = (int)Math.ceil(Math.sqrt(n));
            rows = (int)Math.ceil((double) n / cols);
        }
        int cellW = areaW / cols, cellH = areaH / rows;
        // 08.06：把网格选择落日志。① 现场诊断"角标里认不出是什么"只能靠这行分辨是
        //   版式选错还是缩放失真；② 验证台不必再抄一份同样的计算（抄必漂移，见 PromptLab 教训）。
        log.info("×{} 主件卡: 产品bbox {}×{}({}) → 网格 {}列×{}行, 格内 {}×{}, 缩放比 {}:1",
                mainQty, prod.getWidth(), prod.getHeight(), landscape ? "横长" : "竖长",
                cols, rows, (int)(cellW * 0.88), (int)(cellH * 0.88),
                String.format("%.1f", (double) prod.getWidth() / Math.max(1, (int)(cellW * 0.88))));
        for (int i = 0; i < n; i++) {
            int r = i / cols, c = i % cols;
            // 格内留 6% 间距，fit 保持比例；格不够大时自动缩小(即"放不下就叠放/缩排")
            drawImageFit(g, prod, areaX + c * cellW + (int)(cellW * 0.06), areaY + r * cellH + (int)(cellH * 0.06),
                         (int)(cellW * 0.88), (int)(cellH * 0.88));
        }
        // 右上角「×N」红圆角标（件数兜底，尤其 N>9 时）
        drawQtyBadge(g, cx + cardW, cy, (int)(Math.min(cardW, cardH) * 0.28), mainQty);

        g.dispose();
        return writeJpg(base, batch, seq, skuName);
    }

    /** 「×N」红圆角标：以 (bx,by) 为圆心区右上角画红圆 + 白色"×N"文字。仿 drawAccCard 红「+」圆。 */
    private void drawQtyBadge(Graphics2D g, int bx, int by, int d, int n) {
        int cx = bx - d / 2, cy = by - d / 2;     // 骑在卡右上角
        int sh = Math.max(2, (int)(d * 0.10));
        g.setColor(new Color(0, 0, 0, 45));
        g.fillOval(cx + sh, cy + sh, d, d);
        g.setColor(new Color(0xE0, 0x2B, 0x20));
        g.fillOval(cx, cy, d, d);
        drawFitText(g, "×" + n, cx, cy, d, d, (int)(d * 0.5), Color.WHITE);
    }

    /**
     * 底部胶囊通栏：横跨底部，左右两色块拼接。左块用花洒色加深、右块用花洒色，写文字。
     * 文字用 drawFitText 约束在各自半区内，不超框、留缝隙。
     */
    private void drawBottomBanner(Graphics2D g, BufferedImage base, Color baseBg, String leftTxt, String rightTxt) {
        int W = base.getWidth(), H = base.getHeight();
        int bh = (int)(H * 0.10);
        int by = H - bh - (int)(H * 0.03);
        int bx = (int)(W * 0.04), bw = W - bx * 2;
        int arc = bh;  // 两端大圆角胶囊
        int mid = bx + (int)(bw * 0.42);
        Color leftC  = darken(baseBg, 0.55);
        Color rightC = baseBg;
        // 左半（含左端圆角）
        g.setColor(leftC);
        g.fillRoundRect(bx, by, mid - bx + arc, bh, arc, arc);
        // 右半（含右端圆角）
        g.setColor(rightC);
        g.fillRoundRect(mid - arc, by, bx + bw - mid + arc, bh, arc, arc);
        // 文字（白色，各自半区内自适应）
        drawFitText(g, leftTxt,  bx, by, mid - bx, bh, 56, Color.WHITE);
        drawFitText(g, rightTxt, mid, by, bx + bw - mid, bh, 56, Color.WHITE);
    }

    /**
     * 08.12 对外入口：给一张已生成好的 SKU 图贴上三格规格信息栏，**就地覆写**该文件。
     * 生图链路（FlowController.genReplaceInto）出图后调它，AI 不再负责画这条栏。
     *
     * @param img   已生成的 SKU 图（就地覆写；失败则原样保留，不抛断整条编排）
     * @param cells 各格文字，见 {@link #drawSkuSpecBanner}
     * @return true=已贴上；false=跳过或失败（调用方据此决定是否记 warn，但不应中断出图）
     */
    public boolean stampSkuSpecBanner(File img, java.util.List<String> cells) {
        if (img == null || !img.isFile() || cells == null || cells.isEmpty()) return false;
        try {
            BufferedImage base = ImageIO.read(img);
            if (base == null) { log.warn("[SKU信息栏] 读图失败，跳过: {}", img.getName()); return false; }
            // 统一转 RGB 画布：源图可能是带 alpha 的 PNG，直接 createGraphics 后写 jpg 会出问题
            BufferedImage canvas = new BufferedImage(base.getWidth(), base.getHeight(), BufferedImage.TYPE_3BYTE_BGR);
            Graphics2D g = canvas.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(base, 0, 0, null);
            drawSkuSpecBanner(g, canvas, cells);
            g.dispose();
            ImageIO.write(canvas, "jpeg", img);
            log.info("[SKU信息栏] 已贴: {} ← {}", img.getName(), String.join(" │ ", cells));
            return true;
        } catch (Exception e) {
            log.warn("[SKU信息栏] 贴失败(保留原图): {} - {}", img.getName(), e.getMessage());
            return false;
        }
    }

    /**
     * 08.12：架类 SKU 图的三格白底信息栏（照用户给的统一构图模板：{@code 单个装 │ 双层 │ 产品尺寸：140mm*180mm*300mm}）。
     *
     * <p><b>为什么必须代码画</b>：08.12 实测让 AI 画这条栏，文字虽然没糊，但<b>数字是照抄参考图模板的</b>
     * ——拿一张白底图上零标注的干净图（雪人锅盖架）出图，它照样写出与模板一字不差的
     * {@code 140mm*180mm*300mm}，说明模型根本没在读白底图的尺寸标注。那意味着<b>所有商品的底栏都会
     * 写成同一组数字</b>，比糊掉更危险——糊了看得出来，抄错了看着挺正常，属虚假宣传风险。
     * 故尺寸数字必须由 Java 侧从 SKU 数据算好后精确绘制，不经过模型。
     *
     * <p>版式与 {@link #drawBottomBanner} 的两色版不同（那个是花洒用的深/浅双色块），这里是模板那种
     * 半透明白底 + 细竖线分三格，故单独成方法；但字体/自适应字号/圆角这些基础件都复用现成的。
     *
     * @param cells 各格文字，2~3 格（如 {@code ["单个装","双层","产品尺寸：140mm*180mm*300mm"]}）；
     *              为空或全空白则整条不画
     */
    void drawSkuSpecBanner(Graphics2D g, BufferedImage base, java.util.List<String> cells) {
        if (cells == null || cells.isEmpty()) return;
        java.util.List<String> cs = new java.util.ArrayList<>();
        for (String c : cells) if (c != null && !c.isBlank()) cs.add(c.trim());
        if (cs.isEmpty()) return;

        int W = base.getWidth(), H = base.getHeight();
        int bh = (int) (H * 0.088);                 // 栏高约 8.8%（模板目测同量级）
        int by = H - bh - (int) (H * 0.045);        // 距底 4.5%
        int bx = (int) (W * 0.13), bw = W - bx * 2; // 左右各留 13%，比两色通栏窄，居中更像标签
        int arc = bh;                               // 两端全圆角=胶囊

        Object oldAA = g.getRenderingHint(RenderingHints.KEY_ANTIALIASING);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        // 轻微投影，让标签从场景里浮起来（与卡片同款手法）
        int sh = Math.max(2, bh / 14);
        g.setColor(new Color(0, 0, 0, 38));
        g.fillRoundRect(bx + sh, by + sh, bw, bh, arc, arc);
        // 半透明白底（不用纯白：压在木纹台面上纯白会太生硬）
        g.setColor(new Color(255, 255, 255, 235));
        g.fillRoundRect(bx, by, bw, bh, arc, arc);

        // 分格：最后一格（产品尺寸）字最多，给它更大权重
        int n = cs.size();
        int[] wts = n == 3 ? new int[]{22, 22, 56} : (n == 2 ? new int[]{34, 66} : new int[]{100});
        int totalWt = 0; for (int w : wts) totalWt += w;
        int inset = (int) (bw * 0.035);              // 两端内缩，文字不压到圆角上
        int usable = bw - inset * 2;
        int cx = bx + inset;
        Color txt = new Color(0x3A, 0x33, 0x2C);     // 深棕灰，配奶白底比纯黑柔和
        for (int i = 0; i < n; i++) {
            int cw = (int) ((long) usable * wts[i] / totalWt);
            drawFitText(g, cs.get(i), cx, by, cw, bh, (int) (bh * 0.46), txt);
            // 细竖分隔线（末格后不画）
            if (i < n - 1) {
                int lx = cx + cw;
                g.setColor(new Color(0xC9, 0xC2, 0xB8));
                g.fillRect(lx, by + (int) (bh * 0.22), Math.max(1, W / 512), (int) (bh * 0.56));
            }
            cx += cw;
        }
        if (oldAA != null) g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, oldAA);
    }

    /** 底条/通栏代表色：优先从主图（bgRef）四角采样取均值，主图不可用则退回从生成图采样。整批用同一主图→颜色统一。 */
    private Color bgColor(File bgRef, BufferedImage fallback) {
        if (bgRef != null && bgRef.isFile()) {
            try {
                BufferedImage m = ImageIO.read(bgRef);
                if (m != null) {
                    int W = m.getWidth(), H = m.getHeight();
                    long r = 0, gg = 0, b = 0; int n = 0;
                    int[][] pts = {{(int)(W*0.06),(int)(H*0.10)},{(int)(W*0.94),(int)(H*0.10)},
                                   {(int)(W*0.06),(int)(H*0.90)},{(int)(W*0.94),(int)(H*0.90)},
                                   {(int)(W*0.5),(int)(H*0.5)}};
                    for (int[] p : pts) { int rgb = m.getRGB(p[0], p[1]); r+=(rgb>>16)&0xFF; gg+=(rgb>>8)&0xFF; b+=rgb&0xFF; n++; }
                    return new Color((int)(r/n), (int)(gg/n), (int)(b/n));
                }
            } catch (Exception ignore) {}
        }
        return sampleBgColor(fallback);
    }

    /** 单个配件→规范中文名：底座=银底座、软管=n米软管（米数取文件名）、滤芯=过滤滤芯*N。 */
    private static String accDisplay(File f, String label, int count) {
        String nm = f.getName().replaceAll("\\.[^.]+$", "");
        if ("滤芯".equals(label)) return "过滤滤芯*" + count;
        if ("软管".equals(label)) {
            String m = nm.contains("2米") ? "2" : (nm.contains("1.5") ? "1.5" : "");
            return (m.isEmpty() ? "" : m + "米") + "软管";
        }
        if ("底座".equals(label)) return "银底座";
        return label;
    }

    /** 滤芯卡底条文案：过滤滤芯*N。 */
    private static String filterDisplay(int count) { return "过滤滤芯*" + count; }

    /** 采样左侧边缘像素求平均作为背景代表色（用于横幅同色）。 */
    private Color sampleBgColor(BufferedImage img) {
        int W = img.getWidth(), H = img.getHeight();
        long r = 0, gg = 0, b = 0; int n = 0;
        int x = (int)(W * 0.02);
        for (double fy : new double[]{0.15, 0.30, 0.45, 0.60, 0.75}) {
            int y = (int)(H * fy);
            int rgb = img.getRGB(x, y);
            r += (rgb >> 16) & 0xFF; gg += (rgb >> 8) & 0xFF; b += rgb & 0xFF; n++;
        }
        if (n == 0) return new Color(120, 120, 120);
        return new Color((int)(r / n), (int)(gg / n), (int)(b / n));
    }

    /**
     * 画一张配件大卡：轻微立体阴影 + 白底圆角卡；上半区横排展示配件(抠白底)；
     * 下半区通栏底条(加深背景色)写 label；卡左侧外挂红色正圆 + 白「+」。
     * 文字大小锁死 40px（基于 1024×1024 图）。
     */
    private void drawAccCard(Graphics2D g, int x, int y, int w, int h,
                             java.util.List<File> accImgs, String label, int repeat, Color banner) throws Exception {
        int arc = (int)(Math.min(w, h) * 0.10);
        // 轻微立体阴影
        int sh = (int)(Math.min(w, h) * 0.025);
        g.setColor(new Color(0, 0, 0, 45));
        g.fillRoundRect(x + sh, y + sh, w, h, arc, arc);
        // 白底圆角卡
        g.setColor(Color.WHITE);
        g.fillRoundRect(x, y, w, h, arc, arc);

        // 底条 ~20% 卡高
        int bh = (int)(h * 0.20);
        int by = y + h - bh;
        // 配件展示区（底条以上）
        int areaY = y + (int)(h * 0.07);
        int areaH = by - areaY - (int)(h * 0.04);
        int areaX = x + (int)(w * 0.04);
        int areaW = w - (int)(w * 0.08);

        // 按图片分组：底座/软管各一组(count=1)，滤芯同图合并成一组(count=N)。每组占一个横向格。
        java.util.List<File> groupImg = new java.util.ArrayList<>();
        java.util.List<Integer> groupCnt = new java.util.ArrayList<>();
        if (repeat > 0 && !accImgs.isEmpty()) {           // 兼容旧调用：单图重复 repeat 份
            groupImg.add(accImgs.get(0)); groupCnt.add(repeat);
        } else {
            for (File f : accImgs) {
                int idx = groupImg.indexOf(f);
                if (idx >= 0) groupCnt.set(idx, groupCnt.get(idx) + 1);
                else { groupImg.add(f); groupCnt.add(1); }
            }
        }
        int groups = Math.max(1, groupImg.size());
        int slotW = areaW / groups;
        for (int gi = 0; gi < groupImg.size(); gi++) {
            BufferedImage acc = whiteToTransparent(ImageIO.read(groupImg.get(gi)));
            if (acc == null) continue;
            int slotX = areaX + gi * slotW;
            int cnt = groupCnt.get(gi);
            if (cnt <= 1) {
                // 单件（底座/软管）：填满该格、留 5% 边距
                drawImageFit(g, acc, slotX + (int)(slotW * 0.05), areaY + (int)(areaH * 0.05),
                             (int)(slotW * 0.90), (int)(areaH * 0.90));
            } else {
                // 多件（滤芯）：紧密并排，>5 支则换行叠放，组内铺满该格、几乎无间隙
                int sub = (int)Math.ceil(Math.sqrt((double) cnt));      // 每行支数 ~√n
                int rowsN = (int)Math.ceil((double) cnt / sub);
                int iw = slotW / sub, ih = areaH / rowsN;
                for (int k = 0; k < cnt; k++) {
                    int rr = k / sub, cc = k % sub;
                    drawImageFit(g, acc, slotX + cc * iw, areaY + rr * ih, iw, ih);
                }
            }
        }

        // 底条（加深背景色）+ 仅底部圆角
        g.setColor(banner);
        g.fillRoundRect(x, by, w, bh, arc, arc);
        g.fillRect(x, by, w, bh / 2);
        // 底条文字（白色微软雅黑加粗；最大 40px，超宽自动缩，留内边距，居中）
        if (label != null && !label.isBlank()) {
            drawFitText(g, label, x, by, w, bh, 40, Color.WHITE);
        }

        // 卡左侧外挂红色正圆 + 白「+」
        int d  = (int)(Math.min(w, h) * 0.16);
        int cx = x - d / 2, cyc = y + (h - d) / 2;
        g.setColor(new Color(0, 0, 0, 45));
        g.fillOval(cx + sh / 2, cyc + sh / 2, d, d);
        g.setColor(new Color(0xE0, 0x2B, 0x20));
        g.fillOval(cx, cyc, d, d);
        g.setColor(Color.WHITE);
        int stroke = Math.max(3, (int)(d * 0.10));
        int half   = (int)(d * 0.28);
        int ccx = cx + d / 2, ccy = cyc + d / 2;
        g.fillRect(ccx - half, ccy - stroke / 2, half * 2, stroke);
        g.fillRect(ccx - stroke / 2, ccy - half, stroke, half * 2);
    }

    /**
     * 在 (x,y,w,h) 框内居中绘制文字：字号从 maxFs 起，超框宽/框高则逐级缩小；
     * 07.10#3 修配件框文字被遮挡：单行缩到底仍超宽时，按 " / " 分隔符折成多行绘制，
     * 每行独立缩字，整体垂直居中；无分隔符的超长单行末位补省略号。保证任何 label 都落在内边距框内。
     */
    private void drawFitText(Graphics2D g, String text, int x, int y, int w, int h, int maxFs, Color color) {
        int padX = (int)(w * 0.08), padY = (int)(h * 0.18);
        int maxTw = w - padX * 2, maxTh = h - padY * 2;
        final int floor = 14;   // 字号下限，低于此宁可折行/省略也不再缩（保证清晰可读）

        // 先按单行尝试：从 maxFs 缩到 floor，能放下就单行居中绘制
        int fs = fitSingleLine(g, text, maxTw, maxTh, maxFs, floor);
        if (fs > 0) { drawLineCentered(g, text, x, y, w, h, fs, color); return; }

        // 单行放不下：按 " / " 拆成多行（label 形如「银底座 / 2米软管 / 过滤滤芯*4」）
        String[] rawLines = text.split("\\s*/\\s*");
        java.util.List<String> lines = new java.util.ArrayList<>();
        for (String s : rawLines) { s = s.trim(); if (!s.isEmpty()) lines.add(s); }
        if (lines.size() <= 1) {   // 无分隔符的超长单行：floor 字号 + 省略号截断
            g.setFont(new Font(CJK_FONT, Font.BOLD, floor));
            String clipped = clipToWidth(g.getFontMetrics(), text, maxTw);
            drawLineCentered(g, clipped, x, y, w, h, floor, color);
            return;
        }
        // 多行：每行行高 = maxTh / 行数，逐行取能放下的字号（超宽的行也允许缩到 floor 再省略）
        int rows = lines.size();
        int lineH = maxTh / rows;
        int blockTop = y + (h - lineH * rows) / 2;   // 整体垂直居中
        g.setColor(color);
        for (int i = 0; i < rows; i++) {
            String ln = lines.get(i);
            int lfs = fitSingleLine(g, ln, maxTw, lineH, maxFs, floor);
            if (lfs <= 0) {   // 该行 floor 仍超宽 → 省略号截断
                lfs = floor;
                g.setFont(new Font(CJK_FONT, Font.BOLD, lfs));
                ln = clipToWidth(g.getFontMetrics(), ln, maxTw);
            } else {
                g.setFont(new Font(CJK_FONT, Font.BOLD, lfs));
            }
            java.awt.FontMetrics fm = g.getFontMetrics();
            int lineTop = blockTop + i * lineH;
            int tx = x + (w - fm.stringWidth(ln)) / 2;
            int ty = lineTop + (lineH - fm.getHeight()) / 2 + fm.getAscent();
            g.drawString(ln, tx, ty);
        }
    }

    /** 从 maxFs 缩到 floor，返回首个能放进 (maxTw,maxTh) 的字号；都放不下返回 -1。 */
    private int fitSingleLine(Graphics2D g, String text, int maxTw, int maxTh, int maxFs, int floor) {
        for (int fs = maxFs; fs >= floor; fs -= 2) {
            g.setFont(new Font(CJK_FONT, Font.BOLD, fs));
            java.awt.FontMetrics fm = g.getFontMetrics();
            if (fm.stringWidth(text) <= maxTw && fm.getHeight() <= maxTh) return fs;
        }
        return -1;
    }

    /** 在 (x,y,w,h) 内以指定字号单行居中绘制。 */
    private void drawLineCentered(Graphics2D g, String text, int x, int y, int w, int h, int fs, Color color) {
        g.setFont(new Font(CJK_FONT, Font.BOLD, fs));
        java.awt.FontMetrics fm = g.getFontMetrics();
        int tx = x + (w - fm.stringWidth(text)) / 2;
        int ty = y + (h - fm.getHeight()) / 2 + fm.getAscent();
        g.setColor(color);
        g.drawString(text, tx, ty);
    }

    /** 用当前 FontMetrics 把 text 截到不超过 maxTw，末位补省略号。 */
    private String clipToWidth(java.awt.FontMetrics fm, String text, int maxTw) {
        if (fm.stringWidth(text) <= maxTw) return text;
        String ell = "…";
        int ellW = fm.stringWidth(ell);
        StringBuilder sb = new StringBuilder();
        int wsum = 0;
        for (int i = 0; i < text.length(); i++) {
            int cw = fm.charWidth(text.charAt(i));
            if (wsum + cw + ellW > maxTw) break;
            sb.append(text.charAt(i));
            wsum += cw;
        }
        return sb.append(ell).toString();
    }

    /** 等比缩放把 img 贴进 (x,y,w,h) 居中区域。 */
    private void drawImageFit(Graphics2D g, BufferedImage img, int x, int y, int w, int h) {
        int iw = img.getWidth(), ih = img.getHeight();
        double scale = Math.min((double) w / iw, (double) h / ih);
        int nw = Math.max(1, (int)(iw * scale)), nh = Math.max(1, (int)(ih * scale));
        int nx = x + (w - nw) / 2, ny = y + (h - nh) / 2;
        g.drawImage(downscaleStepwise(img, nw, nh), nx, ny, nw, nh, null);
    }

    /**
     * 逐级折半降采样（08.06 修「×N 角标内产品图模糊扭曲」）。
     *
     * <p>为什么必须分级：单步把 1024px 白底图直接缩到卡内小格（实测 ×2 时每格约 151×56，缩放比 7~18:1），
     * bilinear 每个目标像素只采样源图 2×2 邻域，**其余源像素完全不参与计算**——细节随机取样成噪点，
     * 呈"模糊扭曲的抽象贴图"。这正是出图评估报告二.3 / 三.1 那两条，属图像处理缺陷，改 prompt 无用。
     * 每次至多折半地缩，等效于面积平均，全部源像素都对结果有贡献。
     *
     * <p>放大、或缩小不到 2 倍时原样返回（这些情形单步 bilinear 本来就够）。
     */
    static BufferedImage downscaleStepwise(BufferedImage src, int tw, int th) {
        int w = src.getWidth(), h = src.getHeight();
        if (tw <= 0 || th <= 0 || w <= tw * 2 || h <= th * 2) return src;
        BufferedImage cur = src;
        while (w > tw * 2 && h > th * 2) {
            w = Math.max(tw, w / 2);
            h = Math.max(th, h / 2);
            BufferedImage next = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            Graphics2D gg = next.createGraphics();
            gg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            gg.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            gg.drawImage(cur, 0, 0, w, h, null);
            gg.dispose();
            cur = next;
        }
        return cur;
    }

    /** 白底转透明：RGB 三通道均 >238 的像素 alpha 置 0（去掉白底图的白背景）。 */
    private BufferedImage whiteToTransparent(BufferedImage src) {
        if (src == null) return null;
        int W = src.getWidth(), H = src.getHeight();
        BufferedImage out = new BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                int argb = src.getRGB(x, y);
                int r = (argb >> 16) & 0xFF, gg = (argb >> 8) & 0xFF, b = argb & 0xFF;
                if (r > 238 && gg > 238 && b > 238) out.setRGB(x, y, 0x00FFFFFF);
                else out.setRGB(x, y, argb);
            }
        }
        return out;
    }

    // ===== M20 架类 Java 合成：落地锅盖架（做法一 = 代码摆件 + 上层AI只换背景）=====

    /** 斜插槽坐标：均为相对「架体贴入后 bbox」的比例(0~1)；angleDeg 预留斜插旋转。 */
    public record Slot(double xRatio, double yRatio, double wRatio, double hRatio, double angleDeg) {}

    /**
     * 落地锅盖架「构图底」合成（路线2）：Java 只保证架体1:1不变形 + 大致摆放收纳物，
     * 输出作为 AI 图生图的构图参考底 —— 由 AI 理顺卡位/遮挡/比例（各用所长）。
     * 架体抠图：优先原生 alpha；无 alpha 则中性抠（保护暖白架体）。收纳物白底抠透明后粗摆到右侧槽区。
     * @param collectibles 收纳物白底图（锅盖/砧板侧视），可空→只出架体
     * @param slots        与 collectibles 一一对应的粗摆位置（比例，相对架体bbox）；null→用默认三槽
     */
    public String compositeShelfFloorLid(File rackImg, List<File> collectibles, List<Slot> slots,
                                         String batch, int seq, String skuName) throws Exception {
        int W = 1024, H = 1024;
        BufferedImage canvas = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setColor(new Color(245, 245, 245));   // 浅底占位，AI 后续替换成真实场景
        g.fillRect(0, 0, W, H);

        // 架体：抠透明 + 裁到内容 bbox（去掉大片透明边），居中放大，比例真实
        BufferedImage rack = cropToContent(rackToTransparent(ImageIO.read(rackImg)));
        int rackH = (int) (H * 0.90);
        int rackW = (int) (rackH * rack.getWidth() / (double) rack.getHeight());
        int rx = (W - rackW) / 2, ry = (H - rackH) / 2;
        g.drawImage(rack, rx, ry, rackW, rackH, null);

        // 收纳物粗摆（构图底，不求精确；AI 会理顺卡位）：默认右侧三槽从上到下
        List<Slot> useSlots = (slots != null && !slots.isEmpty()) ? slots : List.of(
                new Slot(0.50, 0.10, 0.52, 0.30, -14),
                new Slot(0.50, 0.34, 0.52, 0.30, -14),
                new Slot(0.50, 0.57, 0.52, 0.30, -14));
        placeCollectiblesInSlots(g, rx, ry, rackW, rackH, collectibles, useSlots);
        // 收纳物贴完后，把架体右侧槽区再画一遍盖顶 → 细杆压在收纳物上，产生"卡进杆缝"的遮挡层次
        if (collectibles != null && !collectibles.isEmpty()) {
            Shape old = g.getClip();
            g.setClip(rx + (int)(rackW * 0.42), ry, (int)(rackW * 0.62), rackH);
            g.drawImage(rack, rx, ry, rackW, rackH, null);
            g.setClip(old);
        }

        g.dispose();
        return writeJpg(canvas, batch, seq, skuName).getAbsolutePath();
    }

    /** 裁到非透明内容的最小 bbox（去掉抠图后四周大片透明区）。 */
    private BufferedImage cropToContent(BufferedImage s) {
        if (s == null) return null;
        int w = s.getWidth(), h = s.getHeight(), mnx = w, mny = h, mxx = 0, mxy = 0;
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++)
                if (((s.getRGB(x, y) >>> 24) & 0xFF) > 16) {
                    if (x < mnx) mnx = x; if (x > mxx) mxx = x;
                    if (y < mny) mny = y; if (y > mxy) mxy = y;
                }
        if (mxx < mnx || mxy < mny) return s;
        return s.getSubimage(mnx, mny, mxx - mnx + 1, mxy - mny + 1);
    }

    /** 架体抠图：有原生 alpha 直接用；否则抠"中性亮背景"(白/灰棋盘格)，保护暖白架体(R 明显>B)。 */
    private BufferedImage rackToTransparent(BufferedImage src) {
        if (src == null) return null;
        int W = src.getWidth(), H = src.getHeight();
        boolean hasAlpha = src.getColorModel().hasAlpha();
        BufferedImage out = new BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                int argb = src.getRGB(x, y);
                if (hasAlpha && ((argb >>> 24) & 0xFF) < 16) { out.setRGB(x, y, 0x00FFFFFF); continue; }
                int r = (argb >> 16) & 0xFF, gg = (argb >> 8) & 0xFF, b = argb & 0xFF;
                // 中性亮像素(棋盘格白/浅灰)：三通道接近且都较亮 → 抠。暖白架体 R-B 差≥8 予以保留。
                boolean neutral = Math.abs(r - gg) <= 6 && Math.abs(gg - b) <= 6 && Math.abs(r - b) <= 6;
                boolean bright = r >= 225 && gg >= 225 && b >= 225;
                if (neutral && bright) out.setRGB(x, y, 0x00FFFFFF);
                else out.setRGB(x, y, argb);
            }
        }
        return out;
    }

    /** 把收纳物贴进斜插槽。侧视素材+槽坐标就绪后填坐标即可，逻辑已通。 */
    private void placeCollectiblesInSlots(Graphics2D g, int rx, int ry, int rackW, int rackH,
                                          List<File> collectibles, List<ShowerCompositor.Slot> slots) throws Exception {
        if (collectibles == null || slots == null) return;
        int n = Math.min(collectibles.size(), slots.size());
        for (int i = 0; i < n; i++) {
            File c = collectibles.get(i);
            if (c == null || !c.isFile()) continue;
            Slot s = slots.get(i);
            BufferedImage item = cropToContent(whiteToTransparent(ImageIO.read(c)));
            if (item == null) continue;
            int sx = rx + (int) (rackW * s.xRatio());
            int sy = ry + (int) (rackH * s.yRatio());
            int sw = (int) (rackW * s.wRatio());
            int sh = (int) (rackH * s.hRatio());
            // 斜插旋转：绕槽区中心转 angleDeg（构图底，AI 会理顺细节）
            Graphics2D gg = (Graphics2D) g.create();
            gg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            gg.rotate(Math.toRadians(s.angleDeg()), sx + sw / 2.0, sy + sh / 2.0);
            drawImageFit(gg, item, sx, sy, sw, sh);
            gg.dispose();
        }
    }


    /** 把 BufferedImage 压成 1024 JPG 存到 sku-gen/<batch>/<seq>_<name>.jpg。 */
    private File writeJpg(BufferedImage img, String batch, int seq, String skuName) throws Exception {
        int max = 1024, w = img.getWidth(), h = img.getHeight();
        BufferedImage out;
        if (w > max || h > max) {
            double scale = Math.min((double) max / w, (double) max / h);
            int nw = (int)(w * scale), nh = (int)(h * scale);
            out = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
            Graphics2D gg = out.createGraphics();
            gg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            gg.drawImage(img, 0, 0, nw, nh, null); gg.dispose();
        } else {
            out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D gg = out.createGraphics(); gg.drawImage(img, 0, 0, null); gg.dispose();
        }
        String safe = skuName == null ? "" : skuName.trim().replaceAll("[\\\\/:*?\"<>|]", "_");
        if (safe.length() > 40) safe = safe.substring(0, 40);
        String fileName = safe.isEmpty() ? (seq + ".jpg") : (seq + "_" + safe + ".jpg");
        File dst = new File(outputDir(batch), fileName);
        javax.imageio.ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        javax.imageio.ImageWriteParam param = writer.getDefaultWriteParam();
        param.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality(0.9f);
        try (javax.imageio.stream.ImageOutputStream ios = ImageIO.createImageOutputStream(dst)) {
            writer.setOutput(ios);
            writer.write(null, new javax.imageio.IIOImage(out, null, null), param);
        } finally { writer.dispose(); }
        return dst;
    }
}
