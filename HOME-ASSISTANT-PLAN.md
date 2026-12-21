# חיישן דלק ב־Home Assistant — תכנון

עודכן: 2026-12-19. סטטוס: **צד האפליקציה מומש ב־1.3** (2026-12-19), ממתין לאימות מול HA אמיתי; צד ה־HA (helper + אוטומציה) עדיין להקמה של רומן לפי המסמך. רומן מעדיף לא לפתוח פורט
MQTT החוצה רק בשביל זה; יש לו גם Nabu Casa וגם DuckDNS.

## הדרך הנבחרת: Webhook + helper

אפליקציית ה־OBD שולחת POST JSON לכתובת webhook של Home Assistant.
אוטומציה ב־HA מעדכנת helper מסוג Number. היתרונות:

- בלי פתיחת פורט נוסף: כתובת ה־webhook החיצונית של Nabu Casa
  (Home Assistant Link) מגיעה ל־HA בלי חשיפה ישירה של הבית.
- בלי Long-Lived Token באפליקציה: נשמר רק מזהה/כתובת webhook אחד,
  שיכול להפעיל רק את האוטומציה הזו.
- ה־helper שורד הפעלה מחדש של HA, אז הערך האחרון נשאר.
- DuckDNS נשאר חלופה לאותו webhook דרך כתובת ה־HA החיצונית הקיימת
  (`/api/webhook/<id>`), אבל Nabu Casa עדיף כי הוא ייעודי לזה.

## צד Home Assistant (הכנה חד־פעמית של רומן)

1. Helper: Settings ← Devices & services ← Helpers ← Create helper ←
   Number. שם: `Kona fuel`, מזהה צפוי `input_number.kona_fuel`,
   מינימום 0, מקסימום 60, צעד 0.5, יחידה `L`, מצב תצוגה: תיבת קלט
   או מחוון לפי טעם. אופציונלי באותו אופן: `input_number.kona_fuel_pct`
   (מינימום 0, מקסימום 100, צעד 0.1, `%`),
   `input_number.kona_odometer` (מינימום 0, מקסימום 999999, צעד 1,
   יחידה `km` — חשוב לא להשאיר מקסימום ברירת מחדל קטן, הקילומטראז׳
   כבר מעל 41,000), ו־`input_datetime.kona_fuel_updated` לזמן עדכון אחרון.
2. Automation עם טריגר Webhook. בטריגר: להשאיר את ה־Webhook ID
   שנוצר, בגלגל השיניים לבטל "Only accessible from the local network"
   כדי ש־Nabu Casa יוכל להגיע, ולהשאיר רק POST.
3. פעולות האוטומציה (YAML לדוגמה):

```yaml
alias: Kona fuel from OBD app
triggers:
  - trigger: webhook
    webhook_id: <המזהה שנוצר>
    allowed_methods:
      - POST
    local_only: false
actions:
  - action: input_number.set_value
    target:
      entity_id: input_number.kona_fuel
    data:
      value: "{{ trigger.json.fuel_liters }}"
  # שתי הפעולות הבאות מוגנות בתנאי: אם לא יצרת את ה־helpers
  # האופציונליים, או שהשדה לא הגיע ב־payload, הן פשוט מדולגות
  # במקום להפיל את האוטומציה בשגיאה.
  - if:
      - condition: template
        value_template: >-
          {{ trigger.json.fuel_pct is defined and
             states('input_number.kona_fuel_pct') not in ['unknown', 'unavailable'] }}
    then:
      - action: input_number.set_value
        target:
          entity_id: input_number.kona_fuel_pct
        data:
          value: "{{ trigger.json.fuel_pct }}"
  - if:
      - condition: template
        value_template: >-
          {{ trigger.json.odometer_km is defined and
             states('input_number.kona_odometer') not in ['unknown', 'unavailable'] }}
    then:
      - action: input_number.set_value
        target:
          entity_id: input_number.kona_odometer
        data:
          value: "{{ trigger.json.odometer_km }}"
mode: single
```

אם יצרת רק את helper הדלק, אפשר גם למחוק את שתי פעולות ה־`if`
ולהשאיר רק את הראשונה — התוצאה זהה.

4. כתובת חיצונית: Settings ← Home Assistant Link ← כרטיס Webhooks ←
   Manage ליד ה־webhook ← העתקת ה־URL הייחודי. את ה־URL מדביקים
   באפליקציית ה־OBD, לא שולחים בצ׳אט.
5. אופציונלי: Template sensor שעוטף את ה־helper כחיישן עם
   `device_class: volume`, יחידה `L`, `state_class: measurement`,
   כדי שיופיע כחיישן רגיל בגרפים ובאוטומציות. ה־helper לבדו מספיק
   לתצוגה ולהתראות סף.

## צד האפליקציה (מומש ב־1.3)

- מדור "Home Assistant" בפרופיל: הפעלה/כיבוי, שדה כתובת webhook
  (נשמרת מוצפנת, לא נרשמת בלוג), כפתור "שלח ערך בדיקה",
  וסטטוס שליחה אחרונה.
- Payload:
  `{"fuel_liters": 29.5, "fuel_pct": 62.8, "odometer_km": 41135, "updated_at": "<ISO-8601>"}`
- שליחה חכמה (1.3, נבחנה ושופרה ב־1.3.2 לבקשת רומן): מפלס עמידה
  יציב (3 דגימות בהסכמה של הערך המרוכך, חציון; דגימה כל ~8 שנ׳)
  נשלח בשינוי 0.5+ ליטר, קילומטראז׳ +5 ק״מ מהשליחה האחרונה, או
  heartbeat של 30 דק׳. בנסיעה ארוכה: לכל היותר כל 10 דק׳ ורק
  בשינוי 1+ ליטר מרוכך. סיום/ניתוק: שינוי 0.5+ ליטר או
  קילומטראז׳ +1 ק״מ, רק אם דלק נקרא בסשן, בלי כפילות ניתוק+סיום.
  אחוז נגזר מהליטרים שנשלחים. תור אופליין של ערך אחד (החדש
  ביותר) עם backoff 1/2/5/10/15 דק׳; חזרת רשת מנסה מיד (רצפת
  30 שנ׳). בלי WorkManager. מה היה קודם ומה שונה:
  `CODE-REVIEW-1.3.2.md`.
- אבטחה: HTTPS בלבד לכתובת חיצונית, בלי לרשום את הכתובת/המזהה
  בלוג אבחון, ואפשרות מחיקת ההגדרה.
- בדיקות: payload, סף שליחה, תור/שליחה חוזרת, וכישלון רשת בלי
  להפיל את המעקב.

## חלופות שנדחו

- MQTT discovery: חיישן הכי "אמיתי", אבל מבחוץ דורש חשיפת broker
  או מנהרה רק בשביל זה. אפשרי בעתיד רק ברשת הביתית.
- REST `POST /api/states/...` עם Long-Lived Token דרך Nabu Casa או
  DuckDNS: עובד, אבל טוקן רחב הרשאות באפליקציה והישות נעלמת
  בהפעלה מחדש של HA עד העדכון הבא.
