/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.agent

/**
 * Used only while the agent server does not serve a usable `/api/agent/schema` (none, or one without
 * the editor fields), and nothing usable was cached. Keys are the live server's flat config keys
 * (profiles API on the agent server, schema version 1, 2026-11-29), so edits land where the agent
 * reads them. The server copy replaces this as soon as it has labels and types, and the editor says
 * which one it shows.
 *
 * Ranges are the server's own (2026-11-29). Speed 0.7–1.3 is also Soniox's documented range
 * (docs.soniox.com/tts/concepts/speech-speed). Voices are the tts-rt-v2 voices checked on 2026-11-29.
 * The turn_mode values are not confirmed by the server yet.
 */
internal object AgentSchemaFallback {
    const val JSON = """
{
  "schema_version": 0,
  "groups": [
    {"key": "voice", "label_fa": "صدا و گفتار"},
    {"key": "turn", "label_fa": "تشخیص پایان حرف"},
    {"key": "model", "label_fa": "مدل‌ها"},
    {"key": "prompt", "label_fa": "دستور ایجنت"},
    {"key": "activation", "label_fa": "چه وقت منشی جواب بدهد"}
  ],
  "fields": [
    {"key": "voice", "group": "voice", "type": "enum", "label_fa": "صدا",
     "options": [{"value": "Brooke"}, {"value": "Grace"}, {"value": "Reid"}, {"value": "Adrian"}, {"value": "Victoria"},
                 {"value": "Iris"}, {"value": "Logan"}, {"value": "Poppy"}, {"value": "Nora"}]},
    {"key": "tts_speed", "group": "voice", "type": "number", "label_fa": "سرعت", "min": 0.7, "max": 1.3, "step": 0.05},
    {"key": "reduce_silence", "group": "voice", "type": "bool", "label_fa": "کم کردن سکوت"},
    {"key": "tts_clean", "group": "voice", "type": "bool", "label_fa": "پاک کردن متن پیش از خواندن", "help_fa": "علامت‌ها خوانده نمی‌شوند."},
    {"key": "tts_numbers", "group": "voice", "type": "bool", "label_fa": "خواندن طبیعی عدد، ساعت و تاریخ"},
    {"key": "human_speech", "group": "voice", "type": "bool", "label_fa": "گفتار انسانی"},
    {"key": "tts_tags", "group": "voice", "type": "bool", "label_fa": "برچسب‌های لحن"},
    {"key": "out_sr", "group": "voice", "type": "int", "label_fa": "نرخ نمونه‌برداری خروجی (هرتز)"},
    {"key": "turn_mode", "group": "turn", "type": "enum", "label_fa": "روش",
     "options": [{"value": "soniox", "label_fa": "روش ۱ (ابری)"}, {"value": "silero_smartturn", "label_fa": "روش ۲ (روی گوشی)"}]},
    {"key": "endpoint_sensitivity", "group": "turn", "type": "number", "label_fa": "حساسیت پایان حرف", "min": -1, "max": 1, "step": 0.1,
     "visible_if": {"key": "turn_mode", "equals": "soniox"}},
    {"key": "max_endpoint_delay_ms", "group": "turn", "type": "int", "label_fa": "حداکثر تأخیر پایان (میلی‌ثانیه)", "min": 500, "max": 3000, "step": 100,
     "visible_if": {"key": "turn_mode", "equals": "soniox"}},
    {"key": "endpoint_latency_level", "group": "turn", "type": "int", "label_fa": "سطح تأخیر پایان", "min": 0, "max": 3,
     "visible_if": {"key": "turn_mode", "equals": "soniox"}},
    {"key": "vad_stop_secs", "group": "turn", "type": "number", "label_fa": "سکوت پایان (ثانیه)", "min": 0.2, "max": 2.0, "step": 0.05,
     "visible_if": {"key": "turn_mode", "equals": "silero_smartturn"}},
    {"key": "interruptions", "group": "turn", "type": "bool", "label_fa": "اجازهٔ قطع کردن حرف ایجنت"},
    {"key": "stt_model", "group": "model", "type": "text", "label_fa": "مدل تبدیل گفتار به متن (STT)"},
    {"key": "stt_terms", "group": "model", "type": "text_list", "label_fa": "واژه‌های کسب‌وکار برای STT"},
    {"key": "llm_model", "group": "model", "type": "text", "label_fa": "مدل زبانی (LLM)"},
    {"key": "temperature", "group": "model", "type": "number", "label_fa": "دما (Temperature)", "min": 0, "max": 2, "step": 0.1},
    {"key": "max_tokens", "group": "model", "type": "int", "label_fa": "حداکثر توکن پاسخ", "min": 16, "max": 2048, "step": 16},
    {"key": "system_prompt", "group": "prompt", "type": "textarea", "label_fa": "دستور ایجنت (System Prompt)"},
    {"key": "secretary_enabled", "group": "activation", "type": "bool", "label_fa": "منشی روشن"},
    {"key": "activate_always", "group": "activation", "type": "bool", "label_fa": "همیشه"},
    {"key": "activate_after_rings", "group": "activation", "type": "bool", "label_fa": "پس از چند زنگ"},
    {"key": "after_rings", "group": "activation", "type": "int", "label_fa": "تعداد زنگ", "min": 1, "max": 15,
     "visible_if": {"key": "activate_after_rings", "equals": "true"}},
    {"key": "activate_after_unanswered", "group": "activation", "type": "bool", "label_fa": "پس از چند تماس بی‌پاسخ پشت سر هم"},
    {"key": "after_unanswered", "group": "activation", "type": "int", "label_fa": "تعداد تماس بی‌پاسخ", "min": 1, "max": 20,
     "visible_if": {"key": "activate_after_unanswered", "equals": "true"}},
    {"key": "activate_off_hours", "group": "activation", "type": "bool", "label_fa": "بیرون از ساعت کاری"},
    {"key": "work_start", "group": "activation", "type": "text", "label_fa": "شروع ساعت کاری (مثل 09:00)"},
    {"key": "work_end", "group": "activation", "type": "text", "label_fa": "پایان ساعت کاری (مثل 18:00)"},
    {"key": "activate_overflow", "group": "activation", "type": "bool", "label_fa": "وقتی خط مشغول است"},
    {"key": "activate_unknown_numbers", "group": "activation", "type": "bool", "label_fa": "فقط شماره‌های ناشناس"},
    {"key": "activate_manual", "group": "activation", "type": "bool", "label_fa": "فقط با دکمه، دستی"},
    {"key": "never_answer", "group": "activation", "type": "text_list", "label_fa": "شماره‌هایی که منشی هرگز جواب ندهد"}
  ]
}
"""
}
