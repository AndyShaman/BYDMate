package com.bydmate.app.ui.automation

import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.PowerOffWiperRule
import com.bydmate.app.data.automation.WaitConditionAction
import com.bydmate.app.data.automation.WaitConditionSpec
import com.bydmate.app.data.automation.serviceStartTrigger
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.telegram.ReportField
import com.bydmate.app.data.telegram.TELEGRAM_REPORT_KIND

private fun tName(lang: String, zh: String, en: String, ru: String): String =
    when (lang) { "zh" -> zh; "ru", "be" -> ru; else -> en }

/** Disabled power-off wiper rule of 4.8: also added once to installs made before it. */
internal fun powerOffWiperTemplate(lang: String): RuleEntity = RuleEntity(
    name = tName(lang, "熄火抬起雨刮", "Wipers up at power-off", "Дворники при выключении"),
    enabled = false,
    triggerLogic = "AND",
    triggers = TriggerDef.listToJson(listOf(
        TriggerDef(
            param = "PowerOff",
            chineseName = "熄火",
            operator = "==",
            value = "true",
            displayName = tName(lang, "车辆熄火", "Car switches off", "Машина выключается"),
            kind = PowerOffWiperRule.KIND,
        ),
    )),
    constraints = TriggerDef.listToJson(listOf(
        TriggerDef(
            "ExtTemp", "车外温度", "<", "0",
            tName(lang, "车外温度 < 0°C", "Outside Temp < 0°C", "Темп. снаружи < 0°C"),
        ),
    )),
    actions = ActionDef.listToJson(listOf(
        ActionDef(
            PowerOffWiperRule.ACTION,
            tName(lang, "雨刮：维修位置", "Wipers: service position", "Дворники: сервисное положение"),
        )
    )),
    cooldownSeconds = 60,
)

/** Disabled starter rules a fresh install gets once, named in [lang]. */
@Suppress("LongMethod") // a data table: one entry per template
internal fun starterTemplates(lang: String): List<RuleEntity> {
    return listOf(
        RuleEntity(
            name = tName(lang, "高速关窗", "Close windows on highway", "Закрыть окна на трассе"),
            enabled = false,
            triggerLogic = "AND",
            triggers = TriggerDef.listToJson(listOf(
                TriggerDef("Speed", "车速", ">", "100",
                    tName(lang, "车速 > 100 km/h", "Speed > 100 km/h", "Скорость > 100 км/ч"))
            )),
            actions = ActionDef.listToJson(listOf(
                ActionDef("车窗关闭",
                    tName(lang, "关闭所有车窗", "Close All Windows", "Закрыть все окна"))
            )),
            cooldownSeconds = 60
        ),
        RuleEntity(
            name = tName(lang, "冬季启动", "Winter start", "Зимний старт"),
            enabled = false,
            triggerLogic = "AND",
            triggers = TriggerDef.listToJson(listOf(
                serviceStartTrigger(tName(lang, "BYDMate 启动", "BYDMate startup", "Запуск BYDMate"))
            )),
            constraints = TriggerDef.listToJson(listOf(
                TriggerDef("ExtTemp", "车外温度", "<", "0",
                    tName(lang, "车外温度 < 0°C", "Outside Temp < 0°C", "Темп. снаружи < 0°C")),
            )),
            actions = ActionDef.listToJson(listOf(
                ActionDef("主驾座椅加热2档",
                    tName(lang, "主驾座椅加热2档", "Driver Heat 2", "Подогрев водителя 2")),
                ActionDef("后视镜加热",
                    tName(lang, "后视镜加热开", "Mirror Heat On", "Подогрев зеркал вкл"))
            )),
            cooldownSeconds = 600
        ),
        RuleEntity(
            name = tName(lang, "低电量ECO", "ECO at low SOC", "Эко при низком заряде"),
            enabled = false,
            triggerLogic = "AND",
            triggers = TriggerDef.listToJson(listOf(
                TriggerDef("SOC", "电量百分比", "<", "15", "SOC < 15%")
            )),
            actions = ActionDef.listToJson(listOf(
                ActionDef("ECO模式", tName(lang, "ECO 模式", "ECO Mode", "ECO режим"))
            )),
            cooldownSeconds = 300
        ),
        RuleEntity(
            name = tName(lang, "夏季制冷", "Summer cooling", "Летнее охлаждение"),
            enabled = false,
            triggerLogic = "AND",
            triggers = TriggerDef.listToJson(listOf(
                serviceStartTrigger(tName(lang, "BYDMate 启动", "BYDMate startup", "Запуск BYDMate"))
            )),
            constraints = TriggerDef.listToJson(listOf(
                TriggerDef("InsideTemp", "车内温度", ">", "30",
                    tName(lang, "车内温度 > 30°C", "Cabin Temp > 30°C", "Темп. салона > 30°C")),
            )),
            actions = ActionDef.listToJson(listOf(
                ActionDef("主驾座椅通风1档",
                    tName(lang, "主驾座椅通风1档", "Driver Vent 1", "Вентиляция водителя 1")),
                ActionDef("自动空调",
                    tName(lang, "自动空调", "Auto AC", "Авто AC"))
            )),
            cooldownSeconds = 600
        ),
        RuleEntity(
            name = tName(lang, "行驶开遮阳帘", "Sunshade while driving", "Шторка при движении"),
            enabled = false,
            triggerLogic = "AND",
            triggers = TriggerDef.listToJson(listOf(
                TriggerDef("Gear", "档位", "==", "4",
                    tName(lang, "档位 = D", "Gear = D", "Передача = D"))
            )),
            actions = ActionDef.listToJson(listOf(
                ActionDef("遮阳帘打开",
                    tName(lang, "遮阳帘打开", "Sunshade Open", "Открыть шторку"))
            )),
            cooldownSeconds = 600
        ),
        RuleEntity(
            name = tName(lang, "充电时空调", "Climate while charging", "Климат при зарядке"),
            enabled = false,
            triggerLogic = "AND",
            triggers = TriggerDef.listToJson(listOf(
                TriggerDef("ChargingStatus", "充电状态", "==", "2",
                    tName(lang, "充电状态 = 充电中", "Charging Status = Charging", "Зарядка = Начата")),
            )),
            constraints = TriggerDef.listToJson(listOf(
                TriggerDef("ExtTemp", "车外温度", "<", "5",
                    tName(lang, "车外温度 < 5°C", "Outside Temp < 5°C", "Темп. снаружи < 5°C"))
            )),
            actions = ActionDef.listToJson(listOf(
                ActionDef("自动空调",
                    tName(lang, "自动空调", "Auto AC", "Авто AC")),
                ActionDef("主驾座椅加热1档",
                    tName(lang, "主驾座椅加热1档", "Driver Heat 1", "Подогрев водителя 1"))
            )),
            cooldownSeconds = 600
        ),
    ) + telegramReportTemplates(lang) + powerOffWiperTemplate(lang)
}

/** «Ждать условие» for the internet, with the editor's own defaults. */
private fun internetWait(name: String): ActionDef = ActionDef(
    command = "",
    displayName = name,
    kind = WaitConditionAction.KIND,
    payload = WaitConditionSpec(
        TriggerDef("", "", "==", "1", name, kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED),
    ).toJson(),
)

/** The two Telegram report rules of 3.19, disabled: also added once to installs made before it. */
internal fun telegramReportTemplates(lang: String): List<RuleEntity> {
    // A local six-language helper: the shared tName above only knows zh/en/ru and falls back to
    // ru for be, en for pl/pt, which ends up in the sent report header (finding #4, 2026-09-27).
    fun tName(zh: String, en: String, ru: String, be: String, pl: String, pt: String, es: String = en): String = when (lang) {
        "zh" -> zh
        "ru" -> ru
        "be" -> be
        "pl" -> pl
        "pt" -> pt
        "es" -> es
        else -> en
    }
    val reportName = tName(
        "Telegram 报告", "Telegram report", "Отчёт в Telegram",
        "Справаздача ў Telegram", "Raport w Telegramie", "Relatório no Telegram", "Informe en Telegram",
    )
    fun report(vararg fields: ReportField) = ActionDef(
        command = "",
        displayName = reportName,
        kind = TELEGRAM_REPORT_KIND,
        payload = telegramReportPayload(fields.toSet(), ""),
    )
    return listOf(
        RuleEntity(
            name = tName(
                "车在哪里", "Where the car is", "Где машина",
                "Дзе машына", "Gdzie jest samochód", "Onde está o carro", "Dónde está el coche",
            ),
            enabled = false,
            triggerLogic = "AND",
            triggers = TriggerDef.listToJson(listOf(
                TriggerDef("Gear", "档位", "==", "1", tName(
                    "档位 = P", "Gear = P", "Передача = P", "Перадача = P", "Bieg = P", "Marcha = P", "Marcha = P",
                ))
            )),
            actions = ActionDef.listToJson(listOf(report(ReportField.LOCATION, ReportField.SOC, ReportField.RANGE))),
            cooldownSeconds = 60
        ),
        RuleEntity(
            name = tName(
                "启动时状态", "Status at start", "Статус при запуске",
                "Стан пры запуску", "Stan przy uruchomieniu", "Status ao iniciar", "Estado al iniciar",
            ),
            enabled = false,
            triggerLogic = "AND",
            triggers = TriggerDef.listToJson(listOf(
                serviceStartTrigger(tName(
                    "BYDMate 启动", "BYDMate startup", "Запуск BYDMate",
                    "Запуск BYDMate", "Uruchomienie BYDMate", "Inicialização do BYDMate", "Inicio de BYDMate",
                ))
            )),
            // The network comes up some seconds after the app does.
            actions = ActionDef.listToJson(listOf(
                internetWait(tName(
                    "等待联网", "Wait for internet", "Ждать интернет",
                    "Чакаць інтэрнэт", "Czekaj na internet", "Esperar internet", "Esperar internet",
                )),
                report(ReportField.SOC, ReportField.RANGE, ReportField.TRIP),
            )),
            cooldownSeconds = 60
        ),
    )
}
