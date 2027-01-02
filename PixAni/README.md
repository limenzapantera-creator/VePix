# PixAni

PixAni es un editor de animación 2D nativo para Android, desarrollado en Kotlin. El proyecto está pensado para funcionar en teléfonos modestos y no utiliza WebView.

## Funciones implementadas en el código

- Lienzo transparente de 480 × 480 píxeles.
- Dibujo con pincel redondo y borrador.
- Herramientas de línea, rectángulo y óvalo.
- Paleta de colores, selector RGB con opacidad, entrada hexadecimal y cuentagotas.
- Relleno por áreas contiguas.
- Dibujo simétrico horizontal y respuesta a la presión del lápiz compatible.
- Regla y cuadrícula superpuestas.
- Zoom táctil, desplazamiento de vista y ajuste de zoom.
- Papel cebolla del fotograma anterior y siguiente, con opacidad independiente configurable y ajustes guardados en el proyecto.
- Crear, duplicar, eliminar, seleccionar y reordenar fotogramas.
- Duración individual por fotograma y control de FPS.
- Deshacer y rehacer con historial limitado.
- Importación de vídeos como secuencia de fotogramas, con límite de 60 cuadros y extracción reducida en Android moderno para moderar el uso de memoria.
- Límite de 120 fotogramas al crear, duplicar e importar imágenes, y al abrir proyectos.
- Lectura de PNG de proyectos con muestreo de resolución y límite de tamaño por entrada ZIP para reducir picos de RAM y rechazar entradas anormalmente grandes.
- Importación de imágenes como nuevos fotogramas.
- Selección rectangular, desplazamiento de regiones, borrado y deselección.
- Transformaciones de regiones seleccionadas: volteo horizontal/vertical, giros de 90°/180° y escalado al 75 %/125 %.
- Guardado y apertura de proyectos `.pixani` mediante ZIP.
- Recuperación automática local.
- Exportación de fotogramas PNG en ZIP.
- Exportación de hoja de sprites PNG con metadatos de secuencia y dimensiones limitadas a 4096 × 4096 para contener el uso de memoria.

## Estado de desarrollo

Estas funciones están presentes en el código fuente, pero todavía requieren compilación y pruebas en dispositivos Android para confirmar su funcionamiento real.

## Pendiente

- Sistema completo de capas independientes por fotograma, con visibilidad y opacidad.
- Ampliar las transformaciones de selección con controles de escala y rotación más precisos, y verificar los límites en pruebas.
- Exportación de vídeo MP4.
- Revisión integral de accesibilidad, memoria y estabilidad.
- Pruebas de compatibilidad y migración de proyectos.

## Compilación

El proyecto Android se encuentra en `app/`. La compilación se mantiene manual para evitar ejecuciones automáticas durante el desarrollo. No se debe considerar una versión APK terminada hasta superar compilación y pruebas funcionales.
