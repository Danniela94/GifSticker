# GifSticker

Aplicación Android para convertir GIF, videos y archivos WebP animados en stickers para WhatsApp Business.

## Funciones

- Recibe GIF, videos y enlaces compartidos desde otras aplicaciones.
- Convierte el contenido a WebP animado compatible con stickers.
- Actualiza un paquete puente en WhatsApp Business con los tres stickers más recientes.
- Permite enviar un sticker desde el panel de stickers de WhatsApp Business después de agregar el paquete.

WhatsApp requiere un mínimo de tres stickers por paquete. Mientras no se hayan creado tres stickers distintos, el paquete se completa con copias del sticker más reciente.

## Requisitos

- Android 7.0 o posterior.
- WhatsApp Business instalado.
- Para compilar: Android Studio y Android SDK configurado.

## Compilar

Abre el proyecto en Android Studio y ejecuta la configuración `app`, o desde una terminal:

```powershell
.\gradlew.bat assembleDebug
```

El APK de depuración aparece en `app/build/outputs/apk/debug/app-debug.apk`.

## Uso

1. Comparte un GIF, video o enlace a GifSticker, o elige un archivo desde la aplicación.
2. Cuando termine la conversión, toca **Actualizar paquete en WhatsApp Business**.
3. La primera vez, confirma la incorporación del paquete en WhatsApp Business.
4. Abre una conversación, entra al panel de stickers y elige el sticker que quieras enviar.

Las conversiones siguientes actualizan el mismo paquete. Para que aparezcan las novedades, abre o vuelve a abrir el panel de stickers de WhatsApp Business.

## Descargar

Los APK publicados están en la sección [Releases](../../releases).
