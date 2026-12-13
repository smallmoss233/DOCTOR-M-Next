#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D InSampler;

layout(location = 0) in vec2 texCoord;

layout(std140) uniform SamplerInfo {
    vec2 OutSize;
    vec2 InSize;
};

layout(std140) uniform CrashConfig {
    float Intensity;
};

// 块名 "Globals" = bindDefaultUniforms 里 setUniform("Globals", ...) 的字面量。
// 成员顺序 = GlobalSettingsUniform 每帧写入序；std140 两侧同一套规则，偏移自动对齐。
// 成员名是 GLSL 侧自用的，不必跟 vanilla 一致——契约只有【块名 + 顺序】。
layout(std140) uniform Globals {
    ivec3 CameraBlockPosition;
    float GlintAlpha;
    vec3 CameraPosition;
    float DayFraction;      // ← (gameTime % 24000 + partialTicks) / 24000，一天 0→1
    vec2 ScreenSize;
    int MenuBlurRadius;
    int RGSS;
};

layout(location = 0) out vec4 fragColor;

void main() {
    vec3 col = texture(InSampler, texCoord).rgb;
    float lum = dot(col, vec3(0.299, 0.587, 0.114));
    vec3 blood = vec3(lum) * vec3(1.0, 0.12, 0.10) + vec3(0.28, 0.0, 0.0);

    // 呼吸：一天 480 拍 → 周期 50t = 2.5s，跟钟同拍；24000 % 50 == 0，跨天无缝不断拍
    float pulse = 0.5 + 0.5 * sin(DayFraction * 6.2831853 * 480.0);

    float aspect = OutSize.x / OutSize.y;
    vec2 d = (texCoord - 0.5) * vec2(aspect, 1.0);
    float edge = smoothstep(0.35, 0.95, length(d));

    // 呼吸调的就是不透明度本身：k 在 62%↔100% 强度之间摆
    float k = mix(0.5, 0.9, edge) * Intensity * (0.62 + 0.38 * pulse);
    fragColor = vec4(mix(col, blood, k), 1.0);
}