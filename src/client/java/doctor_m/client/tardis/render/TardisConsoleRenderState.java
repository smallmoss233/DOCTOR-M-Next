package doctor_m.client.tardis.render;

import doctor_m.tardis.console.TardisConsoleAppearance;
import mosslib.core.render.BedrockModelRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;

import java.util.Map;

public class TardisConsoleRenderState extends BlockEntityRenderState {
    public Identifier appearanceId;
    public Direction facing = Direction.NORTH;
    /** 当前主循环 clip 名（idle / 起飞循环），由状态驱动；null = 不渲染动画。 */
    public String loopAnimName;
    /** 主循环时间（秒，已含代码级取模）。 */
    public float loopElapsedSec;
    /** 控件骨骼覆盖，非循环，与主循环叠加共存。 */
    public Map<String, BedrockModelRenderer.BoneOverride> controlOverrides = Map.of();
    public TardisConsoleAppearance appearance;
}