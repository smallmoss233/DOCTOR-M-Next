#version 330
#extension GL_ARB_separate_shader_objects : require

layout(location = 0) in vec2 texCoord0;
layout(location = 1) in vec4 vertexColor;

uniform sampler2D Sampler0;

layout(location = 0) out vec4 fragColor;

void main() {
    // 只取采样 RGB，alpha 一律由顶点色（fadeAlpha）决定——FBO 里的 alpha 不参与
    fragColor = vec4(texture(Sampler0, texCoord0).rgb, vertexColor.a);
}