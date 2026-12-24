# Compilare ed eseguire KeePassDX KeeShare con Android Studio

## 1. Requisiti

- Android Studio Narwhal 3 Feature Drop (2025.1.3) o successivo (il progetto usa Android
  Gradle Plugin 8.13 e Gradle 8.14).
- Circa 10 GB liberi su disco (SDK, NDK, cache di Gradle).
- Il JDK è già incluso in Android Studio: non serve installarlo a parte.

## 2. Scaricare il codice

Da terminale:

```bash
git clone -b claude/keeshare-sync https://github.com/mountaingrape/KeePassDX.git
```

Oppure da Android Studio: **File → New → Project from Version Control**, incolla
l'indirizzo `https://github.com/mountaingrape/KeePassDX.git`, clona, poi in basso
a destra (o da **Git → Branches**) passa al ramo `origin/claude/keeshare-sync`
con **Checkout**.

## 3. Aprire il progetto

1. **File → Open** e scegli la cartella `KeePassDX` (quella che contiene
   `settings.gradle.kts`).
2. Se chiede "Trust project", conferma.
3. Attendi la sincronizzazione di Gradle (la prima volta può durare parecchi
   minuti: scarica Gradle e tutte le librerie).

### Componenti dell'SDK

Il modulo `crypto` contiene codice nativo (C), quindi servono anche l'NDK e
CMake. Apri **Tools → SDK Manager → SDK Tools**, attiva **Show Package Details**
in basso e installa:

- Android SDK Platform **36** (scheda *SDK Platforms*)
- Android SDK Build-Tools **36**
- NDK (Side by side) **25.2.9519653**
- CMake **3.22.1**

Se la sincronizzazione fallisce con un errore su NDK, CMake o licenze, installa
questi componenti e premi **File → Sync Project with Gradle Files**.

Se dà errori sul JDK: **Settings → Build, Execution, Deployment → Build Tools →
Gradle → Gradle JDK** e scegli il JDK incluso (*jbr-21* o simile; serve almeno
la 17).

## 4. Scegliere la variante giusta

Apri **View → Tool Windows → Build Variants** e, per il modulo `:app`, scegli
**libreDebug**.

- *libre* è la versione senza componenti Google (come quella di F-Droid).
- *debug* è la variante di prova: si chiama **KeePassDX KeeShare** e ha
  identificativo `com.kunzisoft.keepass.libre.keeshare`, quindi si installa
  accanto a KeePassDX ufficiale senza toccarlo.

## 5. Eseguire sul telefono

1. Sul telefono attiva le **Opzioni sviluppatore** (Impostazioni → Info sul
   telefono → tocca 7 volte "Numero build").
2. In Opzioni sviluppatore attiva **Debug USB** (oppure **Debug wireless**).
3. Collega il telefono al PC e accetta la richiesta di autorizzazione.
4. In Android Studio scegli il telefono nel menu dei dispositivi in alto e premi
   **Run ▶** (configurazione `app`).

In alternativa puoi usare un emulatore (**Device Manager → Create Virtual
Device**), ma per provare DAVx5 e il WebDAV di casa è più comodo il telefono
vero.

## 6. Solo l'APK, senza installarlo

**Build → Build App Bundle(s) / APK(s) → Build APK(s)**. Al termine clicca
**locate**: il file è in

```
app/build/outputs/apk/libre/debug/app-libre-debug.apk
```

Da terminale (nella cartella del progetto) si ottiene lo stesso con:

```bash
./gradlew :app:assembleLibreDebug
```

## 7. Eseguire i test

I test di KeeShare non richiedono un telefono. Nel pannello **Project** apri
`database/src/test/java/com/kunzisoft/keepass/tests/keeshare/KeeShareTest.kt`,
clic destro → **Run 'KeeShareTest'**. Per tutti i test del database:

```bash
./gradlew :database:testDebugUnitTest
```

## 8. Usare KeeShare nell'app

1. Apri il database (meglio una copia, durante le prove) e attiva **KeeShare** in
   **menu laterale → Impostazioni → Impostazioni app → Generale**: è spento in
   partenza.
2. Tieni premuto il gruppo da condividere e tocca **⋮ → Modifica**.
3. In fondo al dialogo tocca **Condividi con KeeShare** per aprire le opzioni:
   - *Tipo*: *Sincronizza* (in entrambi i sensi), *Importa* o *Esporta*; il
     pulsante **?** spiega le opzioni;
   - *Password* del file di condivisione (la stessa impostata in KeePassXC);
   - *Mantieni struttura gruppo* se vuoi condividere anche i sottogruppi;
   - *Percorso*: tocca il campo per scegliere un file esistente (per esempio
     dalla cartella WebDAV in DAVx5) oppure **+** per crearne uno nuovo.

   **OK** salva insieme il gruppo e la condivisione, **Annulla** scarta entrambi.
4. La sincronizzazione parte da sola all'apertura del database, dopo ogni
   salvataggio e quando l'app torna in primo piano. Per lanciarla a mano: menu
   laterale → **Sincronizza KeeShare**.
5. Se il WebDAV non è raggiungibile, la condivisione viene saltata e segnata
   *offline*; le modifiche verranno unite alla sincronizzazione successiva.

## 9. Aggiornare il codice

Quando ci sono nuove modifiche sul ramo: **Git → Pull** (o `git pull` da
terminale), poi **Run ▶** di nuovo. Le impostazioni e i database dell'app
installata restano.

## Problemi frequenti

| Problema | Soluzione |
|---|---|
| `SDK location not found` | Apri il progetto da Android Studio: crea da solo `local.properties` con il percorso dell'SDK. |
| `NDK not configured` / errori CMake | Installa NDK 25.2.9519653 e CMake 3.22.1 (punto 3). |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | C'è già un'app con lo stesso identificativo ma firma diversa (per esempio un APK di debug compilato su un altro PC): disinstalla *KeePassDX KeeShare* e riprova. |
| Gradle molto lento o senza memoria | In `gradle.properties` aumenta `org.gradle.jvmargs`, oppure chiudi altri programmi. |
