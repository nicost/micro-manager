package org.micromanager.deconvolution;

import java.awt.Window;
import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.function.BiConsumer;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import net.miginfocom.swing.MigLayout;
import org.micromanager.Studio;
import org.micromanager.data.Coords;
import org.micromanager.data.DataProvider;
import org.micromanager.data.Image;
import org.micromanager.display.DataViewer;
import org.micromanager.display.DisplayWindow;
import org.micromanager.internal.utils.FileDialogs;
import org.micromanager.propertymap.MutablePropertyMapView;

/**
 * Dialog that distills a point spread function from an open z-stack of beads, shows it,
 * and saves it as a TIFF file for use as the measured PSF of a channel.
 */
class BeadPsfDialog extends JDialog {
   private static final long serialVersionUID = 1L;

   private final Studio studio_;
   private final MutablePropertyMapView settings_;
   private final BiConsumer<String, File> onSaved_;
   private final JComboBox<String> input_ = new JComboBox<>();
   private final JComboBox<String> channel_ = new JComboBox<>();

   /**
    * Creates the dialog.
    *
    * @param settings settings of the plugin, which remember the size of the PSF
    * @param onSaved  is told the name of the channel and the file, on the event
    *                 dispatch thread, when a PSF was saved
    */
   BeadPsfDialog(Studio studio, Window parent, MutablePropertyMapView settings,
                 BiConsumer<String, File> onSaved) {
      super(parent, "Point Spread Function From Beads", ModalityType.MODELESS);
      studio_ = studio;
      settings_ = settings;
      onSaved_ = onSaved;
      if (!settings_.containsKey(DeconvolutionPlugin.BEAD_SIZE_XY_UM)) {
         settings_.putDouble(DeconvolutionPlugin.BEAD_SIZE_XY_UM,
               DeconvolutionPlugin.DEFAULT_BEAD_SIZE_XY_UM);
      }
      if (!settings_.containsKey(DeconvolutionPlugin.BEAD_SIZE_Z_UM)) {
         settings_.putDouble(DeconvolutionPlugin.BEAD_SIZE_Z_UM,
               DeconvolutionPlugin.DEFAULT_BEAD_SIZE_Z_UM);
      }

      final JPanel panel = new JPanel(new MigLayout("fillx, wrap 2", "[][grow]"));
      panel.add(new JLabel("<html>Uses a z-stack of fluorescent beads that are smaller than"
            + " the resolution of the<br>microscope (100 to 200 nm), well apart from each"
            + " other, recorded with the same<br>objective, pixel size and z step as the"
            + " data, and not saturated. Of a data set<br>with several positions or time"
            + " points, the stack on screen is used.</html>"), "span 2");
      panel.add(new JLabel("Bead stack:"));
      // Don't add the same data twice (because it has multiple open windows).
      final HashSet<DataProvider> addedProviders = new HashSet<>();
      for (DisplayWindow display : studio_.displays().getAllImageWindows()) {
         if (addedProviders.add(display.getDataProvider())) {
            input_.addItem(display.getName());
         }
      }
      final DataViewer active = studio_.displays().getActiveDataViewer();
      if (active != null) {
         input_.setSelectedItem(active.getName());
      }
      input_.addActionListener(e -> refreshChannels());
      panel.add(input_, "growx");
      panel.add(new JLabel("Channel:"));
      panel.add(channel_, "growx");
      refreshChannels();
      panel.add(new JLabel("Size in xy (um):"));
      panel.add(DeconvolutionConfigurator.numberField(settings_,
            DeconvolutionPlugin.BEAD_SIZE_XY_UM,
            "<html>Width of the point spread function to cut out around every bead."
                  + "<br>Beads closer together than half of this are not used.</html>"));
      panel.add(new JLabel("Size in z (um):"));
      panel.add(DeconvolutionConfigurator.numberField(settings_,
            DeconvolutionPlugin.BEAD_SIZE_Z_UM,
            "<html>Height of the point spread function to cut out around every bead;"
                  + "<br>limited by the height of the stack.</html>"));
      final JButton extractButton = new JButton("Extract");
      extractButton.addActionListener(e -> {
         final DisplayWindow display = selectedDisplay();
         if (display == null) {
            studio_.logs().showMessage("Please open a z-stack of beads first.", this);
            return;
         }
         final int channelIndex = Math.max(channel_.getSelectedIndex(), 0);
         final String channelName = channel_.getSelectedItem() == null
               ? "" : (String) channel_.getSelectedItem();
         extractButton.setEnabled(false);
         final Thread thread = new Thread(() -> {
            try {
               extract(display, channelIndex, channelName);
            } catch (IOException | IllegalArgumentException e2) {
               studio_.logs().showError(e2, "Extracting the point spread function failed: "
                     + e2.getMessage(), this);
            } catch (OutOfMemoryError e2) {
               studio_.logs().showMessage("Not enough memory to read the stack.", this);
            } finally {
               SwingUtilities.invokeLater(() -> extractButton.setEnabled(true));
            }
         }, "Deconvolution PSF from beads");
         thread.setDaemon(true);
         thread.start();
      });
      final JButton closeButton = new JButton("Close");
      closeButton.addActionListener(e -> dispose());
      panel.add(extractButton, "span 2, split 2, align right");
      panel.add(closeButton);

      setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
      getContentPane().add(panel);
      pack();
      setLocationRelativeTo(parent);
   }

   private DisplayWindow selectedDisplay() {
      final Object name = input_.getSelectedItem();
      if (name != null) {
         for (DisplayWindow display : studio_.displays().getAllImageWindows()) {
            if (display.getName().contentEquals((String) name)) {
               return display;
            }
         }
      }
      return null;
   }

   private void refreshChannels() {
      channel_.removeAllItems();
      final DisplayWindow display = selectedDisplay();
      if (display == null) {
         return;
      }
      final DataProvider provider = display.getDataProvider();
      final List<String> names = provider.getSummaryMetadata().getChannelNameList();
      final int count = Math.max(1, provider.getNextIndex(Coords.CHANNEL));
      for (int c = 0; c < count; c++) {
         channel_.addItem(names != null && c < names.size() && !names.get(c).isEmpty()
               ? names.get(c) : "Channel " + (c + 1));
      }
      channel_.setSelectedIndex(Math.min(Math.max(display.getDisplayPosition().getC(), 0),
            count - 1));
   }

   /**
    * Reads the stack, extracts the PSF, shows it and offers to save it.  Runs on a thread
    * of its own.
    */
   private void extract(DisplayWindow display, int channelIndex, String channelName)
         throws IOException {
      final DataProvider provider = display.getDataProvider();
      final int nz = provider.getNextIndex(Coords.Z);
      if (nz < 2) {
         studio_.logs().showMessage("The selected image window does not show a z-stack.",
               this);
         return;
      }
      final Double zStep = provider.getSummaryMetadata().getZStepUm();
      if (zStep == null || zStep == 0.0) {
         studio_.logs().showMessage("The selected data set does not record its z step.",
               this);
         return;
      }
      final double zStepUm = Math.abs(zStep);
      final Coords base = display.getDisplayPosition().copyBuilder().c(channelIndex).build();
      final float[][] stack = new float[nz][];
      int width = 0;
      int height = 0;
      double pixelSizeUm = 0.0;
      float saturation = 0.0f;
      for (int z = 0; z < nz; z++) {
         final Image image = provider.getImage(base.copyBuilder().z(z).build());
         if (image == null) {
            throw new IllegalArgumentException("the z-stack is not complete (slice "
                  + (z + 1) + " is missing)");
         }
         if (image.getNumComponents() != 1) {
            throw new IllegalArgumentException("only grayscale images can be used");
         }
         if (z == 0) {
            width = image.getWidth();
            height = image.getHeight();
            final Double fromImage = image.getMetadata().getPixelSizeUm();
            pixelSizeUm = fromImage == null ? 0.0 : fromImage;
            if (!(pixelSizeUm > 0.0)) {
               throw new IllegalArgumentException("the images have no pixel size");
            }
            final Integer bitDepth = image.getMetadata().getBitDepth();
            if (image.getBytesPerPixel() <= 2) {
               saturation = (1 << (bitDepth != null && bitDepth > 0 && bitDepth <= 16
                     ? bitDepth : 8 * image.getBytesPerPixel())) - 1;
            }
         } else if (image.getWidth() != width || image.getHeight() != height) {
            throw new IllegalArgumentException("the images differ in size");
         }
         stack[z] = DeconvolutionProcessor.toFloat(image);
      }

      final int maxHalfXy = (Math.min(width, height) - 1) / 2;
      final int halfXy = (int) Math.min(maxHalfXy, Math.max(3, Math.round(0.5
            * settings_.getDouble(DeconvolutionPlugin.BEAD_SIZE_XY_UM,
                  DeconvolutionPlugin.DEFAULT_BEAD_SIZE_XY_UM) / pixelSizeUm)));
      // Beads are rarely in the middle of the stack: allow for a quarter of the stack.
      final int halfZ = (int) Math.min(Math.max(1, (nz - 1) / 4), Math.max(1, Math.round(0.5
            * settings_.getDouble(DeconvolutionPlugin.BEAD_SIZE_Z_UM,
                  DeconvolutionPlugin.DEFAULT_BEAD_SIZE_Z_UM) / zStepUm)));
      final BeadPsfExtractor.Result result = BeadPsfExtractor.extract(stack, height, width,
            pixelSizeUm, zStepUm, halfXy, halfZ, saturation);
      studio_.logs().logMessage("Deconvolution: PSF from beads in " + provider.getName()
            + ": " + result.summary().replace('\n', ' '));
      if (result.psf == null) {
         studio_.logs().showMessage(result.summary() + "\n\nNo bead could be used.", this);
         return;
      }
      DeconvolutionConfigurator.showPsf(studio_, result.psf, "PSF from beads " + channelName);
      final Psf psf = result.psf;
      SwingUtilities.invokeLater(() -> {
         studio_.logs().showMessage(result.summary() + "\n\nThe point spread function is "
               + psf.nz + " planes of " + psf.nx + " x " + psf.ny + " pixels, and is shown"
               + " in a new window.\nCheck it, then choose where to save it.", this);
         final File file = FileDialogs.save(this, "Save the point spread function as",
               DeconvolutionConfigurator.PSF_FILE);
         if (file == null) {
            return;
         }
         final File target = file.getName().toLowerCase().matches(".*\\.tiff?")
               ? file : new File(file.getPath() + ".tif");
         try {
            PsfIO.write(psf, target);
            onSaved_.accept(channelName, target);
         } catch (IOException e) {
            studio_.logs().showError(e, "The point spread function could not be saved.",
                  this);
         }
      });
   }
}
