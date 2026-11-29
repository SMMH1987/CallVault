/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.agent

/**
 * Used only while the agent server does not serve `/api/agent/schema` yet (it answers 404), and no
 * schema was cached from an earlier visit. It mirrors the fields of profiles-api-proposal.md
 * (2026-11-29). The server copy replaces it as soon as one exists, and the editor says which one it shows.
 *
 * Limits: speed 0.7–1.3 is Soniox's documented range (docs.soniox.com/tts/concepts/speech-speed).
 * Voices are the scenario presets checked against the live tts-rt-v2 list on 2026-11-29.
 */
internal object AgentSchemaFallback {
    const val JSON = """
{
  "schema_version": 0,
  "groups": [
    {"key": "llm", "label_fa": "مدل زبانی"},
    {"key": "voice", "label_fa": "صدا"},
    {"key": "turn", "label_fa": "تشخیص پایان حرف"},
    {"key": "style", "label_fa": "سبک گفتار"},
    {"key": "phone", "label_fa": "تلفن"},
    {"key": "business", "label_fa": "کسب‌وکار"}
  ],
  "fields": [
    {"key": "name", "group": "business", "type": "text", "label_fa": "نام پروفایل"},
    {"key": "llm_model", "group": "llm", "type": "enum", "label_fa": "مدل",
     "options": [{"value": "gemini-2.5-flash-lite", "label_fa": "Gemini 2.5 Flash-Lite"}]},
    {"key": "system_prompt", "group": "llm", "type": "textarea", "label_fa": "دستور ایجنت"},
    {"key": "voice", "group": "voice", "type": "enum", "label_fa": "صدا",
     "options": [{"value": "Brooke"}, {"value": "Grace"}, {"value": "Reid"}, {"value": "Adrian"}, {"value": "Victoria"},
                 {"value": "Iris"}, {"value": "Logan"}, {"value": "Poppy"}, {"value": "Nora"}]},
    {"key": "speed", "group": "voice", "type": "number", "label_fa": "سرعت", "min": 0.7, "max": 1.3, "step": 0.05},
    {"key": "reduce_silence", "group": "voice", "type": "bool", "label_fa": "کم کردن سکوت"},
    {"key": "base_tags", "group": "voice", "type": "text_list", "label_fa": "برچسب‌های لحن", "help_fa": "حداکثر ۲ برچسب، مثل [warm]"},
    {"key": "turn_detection.mode", "group": "turn", "type": "enum", "label_fa": "روش",
     "options": [{"value": "soniox", "label_fa": "Soniox"}, {"value": "silero_smartturn", "label_fa": "Silero + Smart Turn"}]},
    {"key": "turn_detection.soniox.max_endpoint_delay_ms", "group": "turn", "type": "int", "label_fa": "حداکثر تأخیر پایان (میلی‌ثانیه)",
     "visible_if": {"key": "turn_detection.mode", "equals": "soniox"}},
    {"key": "turn_detection.silero_smartturn.vad_stop_secs", "group": "turn", "type": "number", "label_fa": "سکوت پایان (ثانیه)",
     "min": 0.0, "max": 2.0, "step": 0.05, "visible_if": {"key": "turn_detection.mode", "equals": "silero_smartturn"}},
    {"key": "turn_detection.silero_smartturn.smart_turn", "group": "turn", "type": "bool", "label_fa": "Smart Turn",
     "visible_if": {"key": "turn_detection.mode", "equals": "silero_smartturn"}},
    {"key": "speech_style.formality", "group": "style", "type": "text", "label_fa": "رسمی بودن"},
    {"key": "speech_style.prompt_style", "group": "style", "type": "text", "label_fa": "سبک دستور"},
    {"key": "speech_style.number_style", "group": "style", "type": "text", "label_fa": "شکل خواندن عددها"},
    {"key": "speech_style.max_sentences", "group": "style", "type": "int", "label_fa": "حداکثر جمله در هر پاسخ", "min": 1, "max": 6},
    {"key": "speech_style.disclosure_line", "group": "style", "type": "text", "label_fa": "جملهٔ معرفی ایجنت"},
    {"key": "phone_mode.enabled", "group": "phone", "type": "bool", "label_fa": "حالت تلفن (۸ کیلوهرتز)"},
    {"key": "business_words", "group": "business", "type": "text_list", "label_fa": "واژه‌های کسب‌وکار"}
  ]
}
"""
}
