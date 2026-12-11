# Poznámky – Android offline

Jednoduchá Android aplikácia na poznámky a úlohy. Poznámky sa ukladajú iba lokálne v telefóne.

## Funkcie
- pridanie a úprava poznámky,
- prvý riadok sa používa ako názov,
- uloženie tlačidlom späť,
- voliteľná pripomienka deň pred dátumom úlohy o 8:00,
- upozornenia cez Android notifikácie,
- odstránenie poznámky,
- obnova naplánovaných pripomienok po reštarte telefónu.

## Vytvorenie APK cez GitHub
1. Vytvor nový prázdny GitHub repozitár.
2. Nahraj celý obsah tohto projektu.
3. Otvor kartu **Actions**.
4. Spusti workflow **Build Android APK** (alebo sa spustí automaticky po pushnutí do main/master).
5. V dokončenom behu stiahni artifact **Poznamky-debug**. V ZIP súbore je `app-debug.apk`.
6. Prenes APK do Android telefónu a nainštaluj ho. Android môže požiadať o povolenie inštalácie z daného zdroja.

## Poznámka k pripomienkam
Pri prvom spustení povoľ oznámenia. Android môže pripomienky doručiť s miernym oneskorením, ak nemá povolené presné budíky alebo obmedzuje aplikáciu na pozadí. Pripomienka sa plánuje na 8:00 deň pred zvoleným dátumom.
