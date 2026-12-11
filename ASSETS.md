# 美术资产规范 / Asset Policy

本规范适用于本项目收录的所有美术资产（模型、贴图、音效、字体等），涵盖资产的贡献与使用两个方面。

This document defines the policy for all art assets (models, textures, sounds, fonts, etc.) included in this project, covering both contribution and use.

---

## 一、著作权 / 1. Copyright

1. 资产著作权归创作者所有。本规范不改变、不转让、不共享这一权利。
   Asset copyright remains with the original creator. This policy does not alter, transfer, or share this ownership.

2. 创作者可随时要求停止收录其资产，项目方应配合移除相关文件、引用与署名记录。
   The creator may request removal of their assets at any time. The project will remove the relevant files, references, and credits.

3. 收录到本项目的资产，视为授权项目在项目范围内使用、分发、呈现。该授权不扩展到项目之外。
   Assets accepted into the project are licensed for use, distribution, and display within the project. This license does not extend beyond the project.

---

## 二、署名 / 2. Attribution

项目通过以下方式记录创作者贡献：

The project credits contributors through the following channels:

1. `CREDITS.md` 文件——列出所有资产贡献者及其贡献内容。
   `CREDITS.md` — lists all asset contributors and their contributions.
2. 模型 / 资产文件的 metadata 字段——记录 `author` 或 `contributor`。
   Asset file metadata — records the `author` or `contributor` field.
3. 项目 README、下载页、更新日志中提及。
   Project README, download page, and changelog.

**署名不通过以下方式实现**：

**Attribution is NOT implemented through:**

- 资产本体上的水印、签名、logo
  Watermarks, signatures, or logos on the asset itself
- 玩家正常游玩过程中持续可见的个人标识
  Personal identifiers continuously visible during normal gameplay

---

## 三、默认资产 / 3. Canonical Assets

默认资产是玩家默认加载、代表项目整体形象的资产。

Canonical assets are loaded by default and represent the project's public identity.

**约束：**

1. 不得包含个人水印、logo、签名，或其他与项目内容无关的装饰性标识。
   MUST NOT contain personal watermarks, logos, signatures, or other decorative identifiers unrelated to the project.
2. 不得包含与其主题不符的元素。例如：一个"12 任博士 TARDIS"外观不应带有作者署名标识——12 任博士的 TARDIS 上没有这个元素。
   MUST NOT contain elements inconsistent with its stated subject. Example: a "12th Doctor TARDIS" appearance must not carry author identifiers — the 12th Doctor's TARDIS does not have them.
3. 项目方保留对默认资产最终视觉呈现的决定权。
   The project maintains final say over the visual presentation of canonical assets.

---

## 四、变体资产 / 4. Variant Assets

不符合第三节规范的资产，可作为变体收录。

Assets that do not meet Section 3 may be included as variants.

**变体的性质：**

1. 仅在玩家主动选择后加载，默认不启用。
   Loaded only by explicit player selection. Never enabled by default.
2. 在视觉上、命名上与默认资产明确区分。
   Visually and nominally distinguished from canonical assets.
3. 变体允许保留创作者的个人标识。该标识属于资产内容，不替代第二节所述的署名。
   Variants MAY retain the creator's personal identifiers. Such identifiers are part of the asset content and do not replace the attribution described in Section 2.

---

## 五、提交流程 / 5. Submission

1. 提交资产时，请提供以下信息：
   When submitting, provide:
    - 创作者署名 / Creator name
    - 资产用途（默认 / 变体）/ Intended use (canonical / variant)
    - 授权说明 / License statement
2. 项目方审查后，决定收录为默认资产、变体资产，或不予收录。
   The project reviews and decides: canonical, variant, or rejected.
3. 未通过审查的资产，项目方需向创作者说明原因。
   For rejected assets, the project MUST provide a reason to the creator.

---

## 六、资产的外部使用 / 6. External Use of Assets

1. 本项目收录的美术资产**默认不授权**项目外使用。如需在其他模组、整合包、视频或衍生作品中使用，请先联系项目方说明用途，获得许可后再使用（联系方式见项目 README）。
   Assets included in this project are **not licensed for external use by default**. To use them in another mod, modpack, video, or derivative work, please contact the project team first, describe the intended use, and wait for permission (see the project README for contact information).

2. 若情况紧急、确实无法事先取得联系，可先行使用，但请在能够联系后**尽快通知项目方**补办许可；项目方仍保留要求停止使用或移除资产的权利。
   If the need is genuinely urgent and prior contact is impossible, you may use the assets first, but you MUST notify the project team as soon as contact becomes possible. The project still reserves the right to require discontinuation or removal.

3. 部分资产的著作权属于贡献者本人（见第一节）。对这类资产，项目方需征得原作者同意后才能答复，敬请理解。
   Some assets are copyrighted by their contributors (see Section 1). For these, the project must obtain the original creator's consent before responding; thank you for your understanding.

4. 获得许可后，请在作品中注明资产来自本项目；若原作者另有署名要求，请一并遵守。
   Once permission is granted, please credit the project in your work, and comply with any additional attribution requirements specified by the original creator.

---

## 七、违规处理 / 7. Violations

若已收录的默认资产被发现包含个人标识：

If an included canonical asset is found to contain personal identifiers:

1. 首次发现：通知创作者，请其修改，或将该资产转为变体。
   First occurrence: notify the creator, request modification or re-classification as a variant.
2. 创作者拒绝修改的：将该资产从默认资产中移除，转为变体或下架。
   If declined: remove the asset from canonical, re-classify it as a variant, or remove it entirely.
3. 同一创作者重复违规：暂停其提交资产的权限，直至双方沟通达成一致。
   Repeated violations: suspend the creator's submission privileges pending resolution.

---

## 八、适用范围 / 8. Scope

本规范适用于本项目收录的所有美术资产。代码部分遵循项目 LICENSE（MIT），不在本规范范围内。

This policy applies to all art assets included in this project. Code is governed by the project LICENSE (MIT) and is not covered by this document.

---

## 附：为什么需要这份规范 / Appendix: Why This Policy Exists

在个人作品中，创作者可以自由决定署名方式。

In personal works, creators may choose their attribution style freely.

在团队项目中，默认资产代表的是**整体形象**，而不是任何单一个体。

In team projects, canonical assets represent the **collective identity**, not any single individual.

署名权保护的是"我被记录为贡献者"。

Attribution protects the right to be recorded as a contributor.

水印实现的是"每次你看到它都记得我"。

Watermarks implement "you remember me every time you see it".

本规范保护的，是项目整体的视觉一致性，以及每位贡献者被公正记录的权利。

This policy protects the project's visual consistency and every contributor's right to be fairly recorded.

两者并不冲突：署名记录在文档中，项目呈现在画面里。

The two do not conflict. Attribution lives in documentation; the project lives on screen.