# DeskClock

Zegar biurkowy z pogodą i radiem internetowym dla Androida, zrobiony z myślą o starym tablecie, który ma jeszcze posłużyć na biurku.

![DeskClock](DeskClock.png)

Projekt hobbystyczny, tworzony dla siebie i znajomych. Większość kodu powstała w rozmowach z AI. Nie jest to produkt komercyjny.

## Pobieranie

APK, instrukcja obsługi i lista zmian są w publicznym repozytorium wydań:
**https://github.com/panZaba/DeskClock-releases**

Strona główna projektu i pobieranie najnowszej wersji:
**https://panzaba.github.io/DeskClock-releases/**

Pytania, problemy, błędy zgłaszamy via Facebook:
**https://www.facebook.com/groups/2183071565749290**


Aplikacja ma dwa kanały aktualizacji: stabilny i beta. Sprawdza, czy jest nowa wersja, a plik APK pobiera dopiero po kliknięciu użytkownika. Przed instalacją weryfikuje jego sumę SHA-256.

## Co potrafi

- zegar, pogoda i wydarzenia z kalendarza
- efekty pogodowe, w tym burza, którą można osobno wyłączyć w dzień i w nocy
- ostrzeżenia meteorologiczne IMGW
- cyfrowa ramka na zdjęcia (zbiór zdjęć zmieniany co 3–30 minut)
- radio internetowe z katalogiem stacji, sterowane z telefonu przez przeglądarkę (adres `IP:port`, kod QR), z wyborem głośnika Bluetooth (Android do 11)
- RDS: tytuł aktualnego utworu w polu daty (z metadanych strumienia)
- korektor dźwięku radia: Bass 0–+3 i Mowa (w panelu radia i na stronie WWW)
- aktualizacja uruchamiana ze strony WWW (instalację potwierdza się na tablecie)
- obsługa klawiatury, prezentera i pilota (Bluetooth/USB): przypisywanie klawiszy, osobne akcje dla krótkiego naciśnięcia i przytrzymania, duży komunikat na ekranie; wyłącznik czasowy radia
- edytor układu WYSIWYG: przesuwanie i skalowanie pól na ekranie, automatyczna kopia poprzedniego układu przy każdym zapisie
- eksport i import układu, osobno dla proporcji ekranu 4:3, 20:9 i innych
- instrukcja przy pierwszym uruchomieniu i okno „Co nowego" po każdej aktualizacji

Minimalna wersja Androida: 4.4 (API 19). Najlepiej sprawdzone na Androidzie 7.1.2 (tablet) i na nowszych (telefon). Na Androidach starszych niż 7.1.1 aplikacja dołącza brakujące certyfikaty główne (m.in. Let's Encrypt), żeby katalog stacji i strumienie HTTPS działały.

## Uprawnienia

| Uprawnienie | Po co |
|---|---|
| Internet, stan sieci | pogoda, ostrzeżenia, katalog stacji, sprawdzanie aktualizacji |
| Wi-Fi (stan, zmiana) | nazwa sieci na ekranie, ponowne połączenie po utracie Wi-Fi (Android 4.4–9) |
| Lokalizacja | pogoda w trybie „automatycznie", odczyt nazwy Wi-Fi |
| Kalendarz (odczyt), ustawienia synchronizacji | wydarzenia na ekranie, odświeżenie synchronizacji |
| Instalowanie aplikacji | aktualizacje OTA, po kliknięciu użytkownika |
| Autostart | powrót zegara po restarcie urządzenia |
| Ustawienia dźwięku | korektor radia (Bass/Mowa), tylko dla dźwięku DeskClocka |
| Blokada usypiania | stabilne Wi-Fi podczas grania radia |
| Bluetooth | diagnostyka oraz — na Androidzie do 11 — włączanie/wyłączanie Bluetooth i łączenie sparowanego głośnika z panelu radia lub strony WWW |

Aplikacja nie prosi o dostęp do mikrofonu, aparatu, kontaktów ani zdjęć. Zdjęcia do ramki wybierasz sam w systemowym oknie wyboru — aplikacja dostaje tylko te pliki.

## Sterowanie radiem przez WWW

Gdy opcja jest włączona, aplikacja udostępnia w sieci lokalnej prostą stronę sterowania radiem (także wyłącznik czasowy, odświeżenie, następne zdjęcie ramki, RDS, korektor i aktualizacja aplikacji). **Strona nie ma PIN-u**, więc każdy w tej samej sieci Wi-Fi może zmienić lub usunąć stację oraz przełączyć Bluetooth tabletu. Opcję wyłączysz w ustawieniach („Sterowanie radiem z sieci"). Nie używaj jej w sieciach, którym nie ufasz.

## Źródła danych

- **Open-Meteo** – pogoda ([open-meteo.com](https://open-meteo.com), licencja danych CC BY 4.0)
- **IMGW-PIB** – ostrzeżenia meteorologiczne ([danepubliczne.imgw.pl](https://danepubliczne.imgw.pl)). Dane są bezpłatne do użytku prywatnego, użycie komercyjne wymaga umowy z IMGW-PIB. Źródło należy zawsze wskazywać.
  Źródłem pochodzenia danych jest Instytut Meteorologii i Gospodarki Wodnej – Państwowy Instytut Badawczy. Dane Instytutu Meteorologii i Gospodarki Wodnej – Państwowego Instytutu Badawczego zostały przetworzone.
- **Radio Browser** – katalog stacji radiowych ([radio-browser.info](https://www.radio-browser.info))
- **GitHub** – informacja o wersji, instrukcja i lista zmian

Dla czcionki STIX obowiązuje licencja SIL OFL, jej tekst jest w `app/src/main/assets/licenses/`.

## Uwagi

- Aplikacja jest udostępniana w stanie „tak jak jest", bez gwarancji.
- **Autor nie odpowiada za wypalone ekrany AMOLED.** Stały, jasny obraz przez całą dobę może uszkodzić taki ekran.
- Zasilanie tabletu na stałe i wyjmowanie baterii to osobiste rozwiązanie autora. Robisz to na własną odpowiedzialność.

## Budowanie

Projekt buduje się przez GitHub Actions (`.github/workflows/build.yml`) z podpisem z sekretów repozytorium (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`, `RELEASES_TOKEN`). Własny build wymaga własnego klucza podpisującego i podmiany odcisku certyfikatu `EXPECTED_CERT_SHA256` w `build.yml`.

## Podziękowania ;)

Jeżeli Ci się podobało, to zapraszam tutaj: [buycoffee.to](https://buycoffee.to/panzaba) ale bez ciśnienia. Możesz też kupić kwiatki żonie, albo czekoladę dziecku, też będzie ok ;)

## Licencja

[MIT](LICENSE)
