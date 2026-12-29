# Estabilidad de reproducción Android

## Salvaguardas aplicadas

- El reproductor ya no adelanta automáticamente al detectar una cola de baja amplitud al final de un archivo. El recorte del silencio inicial se conserva; el recorte del final queda desactivado hasta disponer de una validación fiable en dispositivos reales.
- El fundido de salida solo se ejecuta cuando ExoPlayer tiene una siguiente pista cargada.
- Un evento `ConnectivityManager.onLost` no cambia inmediatamente la cola a modo offline. Se vuelve a comprobar el endpoint configurado tras un breve margen para evitar falsos negativos durante cambios entre Wi-Fi y datos móviles.

## Comprobaciones manuales pendientes

1. Reproducir una canción descargada completa, incluyendo pasajes suaves y un final con fade-out.
2. Repetir con el fundido cruzado activado y una cola con varias canciones.
3. Cambiar de Wi-Fi a datos móviles durante la reproducción y comprobar que la pista no se detiene.
4. Reproducir una sola canción con la cola vacía y confirmar que el fundido no la silencia antes de terminar.

La compilación y las pruebas automatizadas no sustituyen estas comprobaciones en el teléfono afectado.
