# Tastatura BT

Aplicație Android care face telefonul să fie tastatură, touchpad și telecomandă media Bluetooth pentru TV, TV box, PC sau tabletă. Pe dispozitivul celălalt nu trebuie instalat nimic.

## Compilare (alege o variantă)

**A. GitHub, fără să instalezi nimic**
1. Fă-ți un cont pe github.com și creează un repository nou.
2. Încarcă tot conținutul acestui folder (inclusiv folderul `.github`).
3. Mergi la tab-ul **Actions**: compilarea pornește singură (cam 3–5 minute).
4. La final, deschide rularea și descarcă artefactul **TastaturaBT-apk**. Dezarhivează-l și instalează `app-debug.apk` pe telefon (permite „surse necunoscute”).

**B. Android Studio:** File → Open → folderul acesta, apoi Run.

## Folosire
1. Deschide aplicația și acceptă permisiunile Bluetooth.
2. Apasă **Fă vizibil**. Pe TV/PC caută dispozitive Bluetooth noi și alege telefonul.
   (Sau, dacă sunt deja asociate, alege dispozitivul din listă și apasă **Conectează**.)
3. Scrii în câmpul de text. Touchpad: un deget mișcă cursorul, atingerea scurtă dă click,
   două degete fac scroll, atingerea scurtă cu două degete dă click dreapta.

## Limitări
- Necesită Android 9 sau mai nou. Câteva telefoane au profilul „HID Device” dezactivat de producător; pe acelea apare un mesaj de eroare.
- Literele sunt trimise în aranjament US. Diacriticele se transformă în litere simple (ș → s).
- Aplicația trebuie să rămână deschisă cât timp o folosești.
