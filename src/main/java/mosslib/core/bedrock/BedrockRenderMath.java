package mosslib.core.bedrock;

import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.List;

/**
 * 基岩模型的渲染数学：欧拉角定序、动画采样、UV 旋转。
 *
 * <p>与渲染器分开，是为了让包围盒计算（{@link BoundingBox}）和渲染器共用
 * <b>同一份</b>变换定义。旧版把这两套数学各自写在客户端渲染器里，包围盒
 * 干脆忽略了骨骼变换 —— 两处不一致正是"UI 里模型偏掉"的根源。
 *
 * <h2>cube 旋转的完整路径</h2>
 * JSON 里的 cube 旋转值不是 Blockbench 内部值 —— 导出时做过
 * {@code (x, y, z) → (-x, -y, z)} 的变换（逐 cube 对照 {@code .bbmodel}
 * 工程文件与导出 JSON 验证一致；该变换自逆，所以还原时再做一次即可）。
 * 因此正确的还原路径是：
 * <ol>
 * <li>{@link BedrockAxes#applyCube} 做一次 {@code (-x, -y, z)}，
 * 把 JSON 值反变换回 Blockbench 内部值；</li>
 * <li>渲染时用 {@link #cubeRotationEuler} 按 {@link #cubeOrder}
 * （当前 {@code XYZ}）组合成四元数。</li>
 * </ol>
 * 两者缺一不可，改动其一必崩。
 *
 * <p>注意敏感性不对称：<b>只有仅绕 Z 轴</b>旋转的 cube（{@code x = y = 0}）
 * 对第 1 步的变换不敏感；仅绕 X、仅绕 Y 的单轴 cube 与三轴 cube 同样受影响。
 * 历史缺陷曾长期被"绕 Z 的单轴 cube 看起来正常"掩盖，表现为"只有三轴 cube
 * 错位"——排查错位时，别拿"单轴 cube 没问题"当反证。
 */
public final class BedrockRenderMath {

    private BedrockRenderMath() {}

    /**
     * 欧拉角定序（6 种排列）。
     *
     * <p><b>命名约定</b>：枚举名的字母顺序即旋转的作用顺序——首字母最先
     * 作用到向量；对应矩阵的书写顺序与之相反（矩阵从右往左作用）。
     * 例如 {@link #XYZ}：先 X → 再 Y → 最后 Z，矩阵 {@code Rz·Ry·Rx}。
     *
     * <p>三轴旋转块的姿态对定序敏感 —— 不同定序组合出不同旋转。当前
     * {@link #cubeOrder} 默认 {@link #XYZ}，与 {@link BedrockAxes#applyCube}
     * 里的 {@code (-x, -y, z)} 反变换配套，两者共同构成完整还原路径。
     */
    public enum EulerOrder {
        /** 先 X → 再 Y → 最后 Z。矩阵 {@code Rz·Ry·Rx}。当前默认。 */
        XYZ,
        /** 先 Z → 再 Y → 最后 X。矩阵 {@code Rx·Ry·Rz}。 */
        ZYX,
        /** 先 Y → 再 X → 最后 Z。矩阵 {@code Rz·Rx·Ry}。 */
        YXZ,
        /** 先 Y → 再 Z → 最后 X。矩阵 {@code Rx·Rz·Ry}。 */
        YZX,
        /** 先 Z → 再 X → 最后 Y。矩阵 {@code Ry·Rx·Rz}。 */
        ZXY,
        /** 先 X → 再 Z → 最后 Y。矩阵 {@code Ry·Rz·Rx}。 */
        XZY;

        /**
         * 按声明顺序循环到下一个定序（XYZ → ZYX → YXZ → YZX → ZXY → XZY → XYZ）。
         * 便于调试时遍历全部定序排查姿态问题。
         */
        public EulerOrder next() {
            EulerOrder[] v = values();
            return v[(ordinal() + 1) % v.length];
        }
    }

    /**
     * cube 与骨骼旋转当前使用的<b>全局</b>定序，影响所有模型。
     *
     * <p>默认 {@link EulerOrder#XYZ}。改它之前先读类 Javadoc：
     * 它必须与 {@link BedrockAxes#applyCube} 的 {@code (-x, -y, z)}
     * 反变换配对。单独改一边会把三轴块炸开。
     *
     * <p>按模型覆盖定序的通道有两条：{@link #cubeRotationEuler(Vector3f, EulerOrder)}
     * （显式传参）与 {@link BedrockAxes#cubeOrder()}（配置字段，当前<b>未被消费</b>，
     * 见其 Javadoc）。
     */
    private static volatile EulerOrder cubeOrder = EulerOrder.XYZ;

    /**
     * 全局 Y↔Z 轴交换。**遗留开关，禁止打开。**
     *
     * <p>历史教训：这个开关曾是全局的，一开就把所有模型一起改掉；
     * 早期版本的共轭公式还写错过，会直接把几何体炸开。
     *
     * <p>现状：{@link #setCubeSwapYZ} 仍是 public，
     * {@link #cubeRotationEuler(Vector3f)}（全局定序重载）仍会消费它——
     * 也就是说它<b>仍然能被打开</b>，只是没有任何调用方应该去打开。
     * 后续应删除 setter 与消费点；删除前保持 false。
     */
    private static volatile boolean swapYZ = false;

    /** 当前全局 cube 定序。 */
    public static EulerOrder cubeOrder() {
        return cubeOrder;
    }

    /** 设置全局 cube 定序（骨骼与 cube 两条通道都受影响）；{@code null} 被忽略。 */
    public static void setCubeOrder(EulerOrder order) {
        if (order != null) cubeOrder = order;
    }

    /** 遗留开关的当前值。正常情况下恒为 false——见 {@code swapYZ} 字段注释。 */
    public static boolean cubeSwapYZ() {
        return swapYZ;
    }

    /** **不要调用。** 遗留开关（见 {@code swapYZ} 字段注释），任何调用方都不应打开它。 */
    public static void setCubeSwapYZ(boolean value) {
        swapYZ = value;
    }

    /**
     * 骨骼旋转的四元数：与 cube 使用同一套全局定序（{@link #cubeOrder}），
     * 不受 {@code swapYZ} 影响。
     *
     * <p>与 cube 统一只是避免长期维护时出现两套不同定义。单轴或整 180° 的
     * 旋转对定序不敏感；多轴组合的骨骼旋转<b>是</b>敏感的——那种情况下
     * 定序选错会直接错。
     */
    public static Quaternionf boneRotationEuler(Vector3f degrees) {
        return euler(degrees, cubeOrder, false);
    }

    /**
     * 用全局定序构造 cube 旋转四元数。
     *
     * <p>参数应当是 {@link BedrockAxes#applyCube} 处理后的值（即已经从
     * JSON 值反变换回 Blockbench 内部值）。直接传原始 JSON 值会错。
     *
     * <p>注意：本方法消费遗留开关 {@code swapYZ}（见字段注释）；
     * 按模型定序的重载 {@link #cubeRotationEuler(Vector3f, EulerOrder)} 不消费。
     */
    public static Quaternionf cubeRotationEuler(Vector3f degrees) {
        return euler(degrees, cubeOrder, swapYZ);
    }

    /**
     * 用指定定序构造 cube 旋转四元数（<b>不消费</b> {@code swapYZ}，
     * 即使该开关被错误地打开）。
     *
     * @param degrees 经 {@link BedrockAxes#applyCube} 处理后的旋转值
     * @param order 该模型导出时使用的定序；{@code null} 表示用全局默认
     */
    public static Quaternionf cubeRotationEuler(Vector3f degrees, EulerOrder order) {
        return euler(degrees, order == null ? cubeOrder : order, false);
    }

    /**
     * 解析 JSON 里的定序写法（大小写不敏感），无法识别时返回 fallback。
     *
     * @param text 定序名称，如 {@code "xyz"}
     * @param fallback 无法识别时的回退值
     */
    public static EulerOrder parseOrder(String text, EulerOrder fallback) {
        if (text == null) return fallback;
        try {
            return EulerOrder.valueOf(text.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    /**
     * 三个分量按给定定序组合成四元数。
     *
     * <p>JOML 里 {@code a.mul(b)} 是 {@code a ← a·b}，所以
     * {@code qz.mul(qy).mul(qx)} 得到 {@code qz·qy·qx}，作用到向量上
     * 是"先 X → 再 Y → 最后 Z"。每个 case 的注释标注了实际矩阵——
     * 注意矩阵从右往左作用，书写顺序与枚举名的字母顺序相反。
     */
    private static Quaternionf euler(Vector3f deg, EulerOrder order, boolean swapAxes) {
        float rx = (float) Math.toRadians(deg.x());
        float ry = (float) Math.toRadians(deg.y());
        float rz = (float) Math.toRadians(deg.z());
        Quaternionf qx = new Quaternionf().rotationX(rx);
        Quaternionf qy = new Quaternionf().rotationY(ry);
        Quaternionf qz = new Quaternionf().rotationZ(rz);
        Quaternionf q = switch (order) {
            case XYZ -> qz.mul(qy).mul(qx); // 矩阵 Rz·Ry·Rx
            case ZYX -> qx.mul(qy).mul(qz); // 矩阵 Rx·Ry·Rz
            case YXZ -> qz.mul(qx).mul(qy); // 矩阵 Rz·Rx·Ry
            case YZX -> qx.mul(qz).mul(qy); // 矩阵 Rx·Rz·Ry
            case ZXY -> qy.mul(qx).mul(qz); // 矩阵 Ry·Rx·Rz
            case XZY -> qy.mul(qz).mul(qx); // 矩阵 Ry·Rz·Rx
        };
        if (swapAxes) {
            // 遗留分支：仅当 swapYZ 被打开时执行（不应发生，见字段注释）。
            // 公式本身是绕 X 轴 90° 的基变换共轭 c·q·c*（c = (cos45°, sin45°, 0, 0)），
            // 把 (w, x, y, z) 映射为 (w, x, -z, y)，即 Y↔Z 轴互换——数学上合法。
            // 问题不在公式：全局开关的设计已被按模型配置取代，且其与 Blockbench
            // 语义是否一致从未验证。字段注释里"写错的公式"指更早的版本。
            q.set(q.w, q.x, -q.z, q.y);
        }
        return q;
    }

    // =========================================================
    // 动画采样
    // =========================================================

    /**
     * 关键帧线性采样。
     *
     * <p>契约：{@code keys} 按时间升序（{@link BedrockParser} 的解析路径
     * 已保证）。时间早于首帧 / 晚于末帧时 clamp 到端点关键帧；区间内二分
     * 查找相邻两帧做线性插值，不做外插。
     *
     * @param keys 关键帧列表；{@code null} 或空表示该通道无动画
     * @param time 采样时间（秒）
     * @return 采样值的<b>新向量</b>（每次调用新建，可安全持有或修改，
     *   不与关键帧共享引用）；该通道没有关键帧时返回 {@code null}
     *   （调用方沿用静态姿态）
     */
    public static Vector3f sample(List<BedrockAnimationModel.Keyframe> keys, float time) {
        if (keys == null || keys.isEmpty()) return null;
        int last = keys.size() - 1;
        if (time <= keys.get(0).time()) return new Vector3f(keys.get(0).value());
        if (time >= keys.get(last).time()) return new Vector3f(keys.get(last).value());
        // 关键帧已按时间升序，二分查找。
        int lo = 0, hi = last;
        while (lo + 1 < hi) {
            int mid = (lo + hi) >>> 1;
            if (keys.get(mid).time() <= time) lo = mid;
            else hi = mid;
        }
        BedrockAnimationModel.Keyframe a = keys.get(lo);
        BedrockAnimationModel.Keyframe b = keys.get(hi);
        float span = b.time() - a.time();
        // 防御：按升序契约 span 恒为正，此守卫只为避免异常输入下除零
        float f = span <= 0f ? 0f : (time - a.time()) / span;
        return new Vector3f(a.value()).lerp(b.value(), f);
    }

    // =========================================================
    // UV 旋转
    // =========================================================

    /**
     * 把某个面的四个角映射到贴图 UV 矩形上，并应用面内旋转。
     *
     * <p>角序固定为：0 = 左上、1 = 左下、2 = 右下、3 = 右上（从面外侧看）。
     * 旋转在归一化的 UV 矩形内按 90° 的倍数进行，90°×4 复合回恒等。
     *
     * <p>本方法只负责旋转，有两个边界行为：{@link BedrockGeometryModel.FaceUv#flipU}
     * / {@code flipV} 不在此处理；非 90° 倍数的 {@code uvRotation} 不会被
     * 拒绝，而是落入 default 分支按 0° 处理（解析器不校验该字段，
     * 见 {@link BedrockParser}）。
     *
     * @param face 面的 UV 矩形（本方法读取其 {@code uvRotation}）
     * @param uMin 贴图集内该矩形的归一化横向下界
     * @param uMax 贴图集内该矩形的归一化横向上界
     * @param vMin 贴图集内该矩形的归一化纵向下界
     * @param vMax 贴图集内该矩形的归一化纵向上界
     * @param outU 长度为 4 的输出数组（横向 UV）
     * @param outV 长度为 4 的输出数组（纵向 UV）
     */
    public static void faceUvs(BedrockGeometryModel.FaceUv face, float uMin, float uMax, float vMin, float vMax, float[] outU, float[] outV) {
        outU[0] = uMin;
        outV[0] = vMin;
        outU[1] = uMin;
        outV[1] = vMax;
        outU[2] = uMax;
        outV[2] = vMax;
        outU[3] = uMax;
        outV[3] = vMin;
        int rotation = ((face.uvRotation() % 360) + 360) % 360;
        if (rotation == 0) return;
        float cx = (uMin + uMax) * 0.5f;
        float cy = (vMin + vMax) * 0.5f;
        float hw = (uMax - uMin) * 0.5f;
        float hh = (vMax - vMin) * 0.5f;
        for (int i = 0; i < 4; i++) {
            float nx = hw == 0f ? 0f : (outU[i] - cx) / hw;
            float ny = hh == 0f ? 0f : (outV[i] - cy) / hh;
            float rx;
            float ry;
            switch (rotation) {
                case 90 -> { rx = -ny; ry = nx; }
                case 180 -> { rx = -nx; ry = -ny; }
                case 270 -> { rx = ny; ry = -nx; }
                default -> { rx = nx; ry = ny; }
            }
            outU[i] = cx + rx * hw;
            outV[i] = cy + ry * hh;
        }
    }
}