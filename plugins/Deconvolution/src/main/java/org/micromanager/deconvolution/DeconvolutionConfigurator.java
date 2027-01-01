package org.micromanager.deconvolution;

import com.google.common.eventbus.Subscribe;
import java.awt.Dimension;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSeparator;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ProgressMonitor;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.DefaultTableModel;
import net.miginfocom.swing.MigLayout;
import org.micromanager.PropertyMap;
import org.micromanager.Studio;
import org.micromanager.cuda.CudaFftLibrary;
import org.micromanager.data.Coords;
import org.micromanager.data.DataProvider;
import org.micromanager.data.Datastore;
import org.micromanager.data.Image;
import org.micromanager.data.ProcessorConfigurator;
import org.micromanager.data.ProcessorContext;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.display.DataViewer;
import org.micromanager.display.DisplayWindow;
import org.micromanager.display.internal.event.DataViewerAddedEvent;
import org.micromanager.display.internal.event.DataViewerWillCloseEvent;
import org.micromanager.internal.utils.FileDialogs;
import org.micromanager.internal.utils.GUIUtils;
import org.micromanager.internal.utils.NumberUtils;
import org.micromanager.internal.utils.WindowPositioning;
import org.micromanager.pluginutilities.PluginUtilities;
import org.micromanager.propertymap.MutablePropertyMapView;

/**
 * Settings dialog of the Deconvolution processor.
 */
class DeconvolutionConfigurator implements ProcessorConfigurator {
   private static final String ALL_CHANNELS = "(all channels)";
   /** Order in which existing data is processed: z runs fastest. */
   private static final String[] STACK_ORDER = {
      Coords.STAGE_POSITION, Coords.TIME_POINT, Coords.CHANNEL, Coords.Z_SLICE,
   };
   private static final String[] DOUBLE_KEYS = {
      DeconvolutionPlugin.NA, DeconvolutionPlugin.IMMERSION_INDEX,
      DeconvolutionPlugin.EXCITATION_NM, DeconvolutionPlugin.EMISSION_NM,
      DeconvolutionPlugin.PINHOLE_UM, DeconvolutionPlugin.SHEET_FWHM_UM,
      DeconvolutionPlugin.CAMERA_OFFSET, DeconvolutionPlugin.PHOTONS_PER_COUNT,
      DeconvolutionPlugin.MAX_ITERATIONS, DeconvolutionPlugin.SEED,
   };
   private static final String[] STRING_KEYS = {
      DeconvolutionPlugin.MODALITY, DeconvolutionPlugin.CHANNEL_TABLE,
      DeconvolutionPlugin.CHANNEL, DeconvolutionPlugin.OUTPUT_OPTION,
      DeconvolutionPlugin.OUTPUT_PATH, DeconvolutionPlugin.CUDA_DEVICE,
   };
   private static final String[] BOOLEAN_KEYS = {
      DeconvolutionPlugin.GRADIENT_CONSENSUS, DeconvolutionPlugin.STOP_WHEN_EITHER,
      DeconvolutionPlugin.SHOW, DeconvolutionPlugin.USE_CUDA,
   };
   private static final String[] TABLE_COLUMNS = {
      "Channel", "Excitation (nm)", "Emission (nm)", "Measured PSF file",
   };
   static final FileDialogs.FileType PSF_FILE = new FileDialogs.FileType(
         "DECONVOLUTION_PSF", "Point spread function (TIFF z-stack)",
         System.getProperty("user.home") + "/PSF.tif", true, "tif", "tiff");
   /** Largest size of the PSF that is shown, in planes and pixels from the center. */
   private static final int SHOW_HALF_PLANES = 40;
   private static final int SHOW_HALF_PIXELS = 64;

   private static final String HELP_URL = "https://micro-manager.org/Deconvolution";
   private static final String CUFFT_HINT =
         "Stacks can be deconvolved on this GPU right away.  It will be faster still\n"
         + "with NVIDIA's FFT library cuFFT.  cuFFT does not come with the NVIDIA\n"
         + "driver: it is part of the free NVIDIA CUDA Toolkit.  To install it:\n"
         + "\n"
         + "1. Type nvidia-smi in a Command Prompt.  The \"CUDA Version\" in the top line\n"
         + "    is the newest toolkit version that the NVIDIA driver of this computer\n"
         + "    supports (update the driver if it is lower than 11).\n"
         + "2. Download the CUDA Toolkit, version 11, 12 or 13, but not newer than the\n"
         + "    version of step 1, from\n"
         + "        https://developer.nvidia.com/cuda-downloads\n"
         + "    (older versions: https://developer.nvidia.com/cuda-toolkit-archive).\n"
         + "3. Run the installer.  The Express installation is fine; in a Custom\n"
         + "    installation, the CUDA runtime libraries are the part that is needed.\n"
         + "4. Restart Micro-Manager.\n"
         + "\n"
         + "The plugin finds cuFFT through the environment variable CUDA_PATH, which the\n"
         + "installer sets (on Linux: CUDA_HOME, CUDA_PATH or LD_LIBRARY_PATH).  To check,\n"
         + "look in the Core Log after a deconvolution for a line like\n"
         + "        Deconvolution: using CUDA on 0: NVIDIA RTX A4000, cuFFT (cufft64_11)\n"
         + "Without cuFFT, that line ends in \"built-in FFT\".\n"
         + "\n"
         + "This message is shown only once.";

   private final Studio studio_;
   private final MutablePropertyMapView settings_;
   private JDialog dialog_;
   /** Open data sets that can be processed, by the name of their window. */
   private JComboBox<String> input_;
   private DefaultTableModel tableModel_;
   private JTable table_;
   private boolean registeredForDisplayEvents_ = false;

   private static DeconvolutionConfigurator shared_;

   /**
    * Returns the one settings dialog of the plugin, which is shared by the
    * processing pipeline (Plugins &gt; On-The-Fly Image Processing) and the menu
    * entry (Plugins &gt; Analysis), creating it when needed.
    *
    * @param settings settings remembered by the pipeline; may be empty
    */
   static synchronized DeconvolutionConfigurator shared(PropertyMap settings, Studio studio) {
      if (shared_ == null) {
         shared_ = new DeconvolutionConfigurator(studio);
      }
      // An open dialog shows what is stored; do not change that behind its back.
      if (shared_.dialog_ == null || !shared_.dialog_.isDisplayable()) {
         shared_.applyPipelineSettings(settings);
      }
      return shared_;
   }

   /** Whether the dialog is on screen. */
   boolean isShowing() {
      return dialog_ != null && dialog_.isDisplayable() && dialog_.isVisible();
   }

   private DeconvolutionConfigurator(Studio studio) {
      studio_ = studio;
      settings_ = studio_.profile().getSettings(this.getClass());

      // Defaults for anything never set.
      putDefault(DeconvolutionPlugin.NA, DeconvolutionPlugin.DEFAULT_NA);
      putDefault(DeconvolutionPlugin.IMMERSION_INDEX,
            DeconvolutionPlugin.DEFAULT_IMMERSION_INDEX);
      putDefault(DeconvolutionPlugin.EXCITATION_NM, DeconvolutionPlugin.DEFAULT_EXCITATION_NM);
      putDefault(DeconvolutionPlugin.EMISSION_NM, DeconvolutionPlugin.DEFAULT_EMISSION_NM);
      putDefault(DeconvolutionPlugin.PINHOLE_UM, DeconvolutionPlugin.DEFAULT_PINHOLE_UM);
      putDefault(DeconvolutionPlugin.SHEET_FWHM_UM, DeconvolutionPlugin.DEFAULT_SHEET_FWHM_UM);
      putDefault(DeconvolutionPlugin.CAMERA_OFFSET, DeconvolutionPlugin.DEFAULT_CAMERA_OFFSET);
      putDefault(DeconvolutionPlugin.PHOTONS_PER_COUNT,
            DeconvolutionPlugin.DEFAULT_PHOTONS_PER_COUNT);
      putDefault(DeconvolutionPlugin.MAX_ITERATIONS,
            DeconvolutionPlugin.DEFAULT_MAX_ITERATIONS);
      putDefault(DeconvolutionPlugin.SEED, 0.0);
      putDefault(DeconvolutionPlugin.MODALITY, TheoreticalPsf.Modality.WIDEFIELD.name());
      putDefault(DeconvolutionPlugin.CHANNEL_TABLE, "");
      putDefault(DeconvolutionPlugin.CHANNEL, "");
      putDefault(DeconvolutionPlugin.OUTPUT_OPTION, DeconvolutionPlugin.OPTION_RAM);
      putDefault(DeconvolutionPlugin.OUTPUT_PATH, "");
      putDefault(DeconvolutionPlugin.GRADIENT_CONSENSUS, true);
      putDefault(DeconvolutionPlugin.STOP_WHEN_EITHER, true);
      putDefault(DeconvolutionPlugin.SHOW, true);
      putDefault(DeconvolutionPlugin.USE_CUDA, false);
   }

   /** Takes over whatever the pipeline remembered. */
   private void applyPipelineSettings(PropertyMap settings) {
      for (String key : DOUBLE_KEYS) {
         if (settings.containsKey(key)) {
            settings_.putDouble(key, settings.getDouble(key, 0.0));
         }
      }
      for (String key : STRING_KEYS) {
         if (settings.containsKey(key)) {
            settings_.putString(key, settings.getString(key, ""));
         }
      }
      for (String key : BOOLEAN_KEYS) {
         if (settings.containsKey(key)) {
            settings_.putBoolean(key, settings.getBoolean(key, false));
         }
      }
   }

   private void putDefault(String key, double value) {
      if (!settings_.containsKey(key)) {
         settings_.putDouble(key, value);
      }
   }

   private void putDefault(String key, String value) {
      if (!settings_.containsKey(key)) {
         settings_.putString(key, value);
      }
   }

   private void putDefault(String key, boolean value) {
      if (!settings_.containsKey(key)) {
         settings_.putBoolean(key, value);
      }
   }

   /**
    * Text field tied to a numeric setting.  The setting follows the field
    * whenever its content is a valid number.
    */
   static JTextField numberField(final MutablePropertyMapView settings, final String key,
                                 String tooltip) {
      final JTextField field = new JTextField(formatNumber(settings.getDouble(key, 0.0)), 8);
      field.setToolTipText(tooltip);
      field.getDocument().addDocumentListener(new DocumentListener() {
         private void update() {
            try {
               settings.putDouble(key, NumberUtils.displayStringToDouble(field.getText()));
            } catch (ParseException | NumberFormatException e) {
               // Incomplete input; keep the previous value.
            }
         }

         @Override
         public void insertUpdate(DocumentEvent e) {
            update();
         }

         @Override
         public void removeUpdate(DocumentEvent e) {
            update();
         }

         @Override
         public void changedUpdate(DocumentEvent e) {
            update();
         }
      });
      return field;
   }

   private JTextField numberField(String key, String tooltip) {
      return numberField(settings_, key, tooltip);
   }

   /** Full precision, unlike NumberUtils.doubleToDisplayString: 0.001 must survive. */
   private static String formatNumber(double value) {
      if (value == Math.rint(value) && Math.abs(value) < 1e9) {
         return Long.toString((long) value);
      }
      return Double.toString(value);
   }

   private JCheckBox checkBox(String text, final String key, String tooltip) {
      final JCheckBox box = new JCheckBox(text, settings_.getBoolean(key, false));
      box.setToolTipText(tooltip);
      box.addActionListener(e -> settings_.putBoolean(key, box.isSelected()));
      return box;
   }

   @Override
   public void showGUI() {
      if (dialog_ != null && dialog_.isDisplayable()) {
         dialog_.toFront();
         return;
      }
      final JPanel panel = new JPanel(new MigLayout("fillx, wrap 3", "[][grow][]"));

      panel.add(new JLabel("<html><b>Microscope</b></html>"), "span 3");
      panel.add(new JLabel("Type:"));
      final JComboBox<TheoreticalPsf.Modality> modalityCombo =
            new JComboBox<>(TheoreticalPsf.Modality.values());
      modalityCombo.setSelectedItem(TheoreticalPsf.Modality.fromName(
            settings_.getString(DeconvolutionPlugin.MODALITY, "")));
      modalityCombo.setToolTipText("<html>Sets the shape of the theoretical point spread"
            + " function.<br>Not used for channels with a measured one.</html>");
      panel.add(modalityCombo, "span 2, growx");
      panel.add(new JLabel("Objective NA:"));
      panel.add(numberField(DeconvolutionPlugin.NA, "Numerical aperture of the objective"),
            "wrap");
      panel.add(new JLabel("Immersion index:"));
      panel.add(numberField(DeconvolutionPlugin.IMMERSION_INDEX,
            "Refractive index of the immersion medium: 1.0 air, 1.33 water, 1.515 oil"),
            "wrap");
      final JLabel pinholeLabel = new JLabel("Pinhole (um):");
      panel.add(pinholeLabel);
      final JTextField pinholeField = numberField(DeconvolutionPlugin.PINHOLE_UM,
            "<html>Diameter of the pinhole divided by the magnification up to the pinhole."
                  + "<br>For example 0.5 for the 50 um pinholes of a spinning disk behind a"
                  + " 100x objective.</html>");
      panel.add(pinholeField, "wrap");
      final JLabel sheetLabel = new JLabel("Sheet thickness (um):");
      panel.add(sheetLabel);
      final JTextField sheetField = numberField(DeconvolutionPlugin.SHEET_FWHM_UM,
            "Full width at half maximum of the light sheet");
      panel.add(sheetField, "wrap");
      final JLabel excitationLabel = new JLabel("Excitation (nm):");
      panel.add(excitationLabel);
      final JTextField excitationField = numberField(DeconvolutionPlugin.EXCITATION_NM,
            "Excitation wavelength for channels that are not listed below");
      panel.add(excitationField, "wrap");
      panel.add(new JLabel("Emission (nm):"));
      panel.add(numberField(DeconvolutionPlugin.EMISSION_NM,
            "<html>Emission wavelength (center of the emission filter) for channels that"
                  + " are not listed below</html>"), "wrap");
      final Runnable enableModalityControls = () -> {
         final Object modality = modalityCombo.getSelectedItem();
         final boolean confocal = modality == TheoreticalPsf.Modality.CONFOCAL;
         final boolean lightSheet = modality == TheoreticalPsf.Modality.LIGHT_SHEET;
         pinholeLabel.setEnabled(confocal);
         pinholeField.setEnabled(confocal);
         excitationLabel.setEnabled(confocal);
         excitationField.setEnabled(confocal);
         sheetLabel.setEnabled(lightSheet);
         sheetField.setEnabled(lightSheet);
      };
      modalityCombo.addActionListener(e -> {
         settings_.putString(DeconvolutionPlugin.MODALITY,
               ((TheoreticalPsf.Modality) modalityCombo.getSelectedItem()).name());
         enableModalityControls.run();
      });
      enableModalityControls.run();

      panel.add(new JSeparator(), "span 3, growx");
      panel.add(new JLabel("<html><b>Channels</b> (wavelengths, or a measured point spread"
            + " function)</html>"), "span 3");
      addChannelTable(panel);

      panel.add(new JSeparator(), "span 3, growx");
      panel.add(new JLabel("<html><b>Camera</b></html>"), "span 3");
      panel.add(new JLabel("Offset (counts):"));
      panel.add(numberField(DeconvolutionPlugin.CAMERA_OFFSET,
            "<html>What the camera reports without light: the mean of a dark image."
                  + "<br>Often 100 for sCMOS cameras.</html>"), "wrap");
      panel.add(new JLabel("Photons per count:"));
      panel.add(numberField(DeconvolutionPlugin.PHOTONS_PER_COUNT,
            "<html>Photo-electrons per camera count (the conversion gain), from the data"
                  + " sheet of the camera.<br>For an EMCCD camera, divide by the EM gain"
                  + " and by 2.<br>Gradient consensus relies on this number and on the"
                  + " offset.</html>"), "wrap");

      panel.add(new JSeparator(), "span 3, growx");
      panel.add(new JLabel("<html><b>Deconvolution</b></html>"), "span 3");
      final JCheckBox consensusBox = checkBox("Gradient consensus",
            DeconvolutionPlugin.GRADIENT_CONSENSUS,
            "<html>Changes the image only where two random halves of the photons agree,"
                  + " and ends<br>when more iterations would no longer improve it."
                  + " Without it, the number of<br>iterations below is carried out."
                  + "</html>");
      panel.add(consensusBox, "span 3");
      final JLabel iterationsLabel = new JLabel();
      panel.add(iterationsLabel);
      panel.add(numberField(DeconvolutionPlugin.MAX_ITERATIONS,
            "With gradient consensus: the number of iterations at most"), "wrap");
      final JCheckBox eitherBox = checkBox("End when either half of the photons says so",
            DeconvolutionPlugin.STOP_WHEN_EITHER,
            "<html>The safer choice, with fewer artifacts. Without it, the iterations go"
                  + " on until<br>both halves of the photons fit worse than before.</html>");
      panel.add(eitherBox, "span 3");
      final JLabel seedLabel = new JLabel("Random seed:");
      panel.add(seedLabel);
      final JTextField seedField = numberField(DeconvolutionPlugin.SEED,
            "The same seed gives the same result for the same data");
      panel.add(seedField, "wrap");
      final Runnable enableConsensusControls = () -> {
         final boolean consensus = consensusBox.isSelected();
         iterationsLabel.setText(consensus ? "Iterations (at most):" : "Iterations:");
         eitherBox.setEnabled(consensus);
         seedLabel.setEnabled(consensus);
         seedField.setEnabled(consensus);
      };
      consensusBox.addActionListener(e -> enableConsensusControls.run());
      enableConsensusControls.run();

      panel.add(new JLabel("Channel:"));
      final JComboBox<String> channelCombo = new JComboBox<>();
      new PluginUtilities(studio_).populateWithChannels(channelCombo);
      channelCombo.insertItemAt(ALL_CHANNELS, 0);
      final String channel = settings_.getString(DeconvolutionPlugin.CHANNEL, "");
      if (channel.isEmpty()) {
         channelCombo.setSelectedIndex(0);
      } else {
         boolean found = false;
         for (int i = 0; i < channelCombo.getItemCount(); i++) {
            found = found || channel.equals(channelCombo.getItemAt(i));
         }
         if (!found) {
            channelCombo.addItem(channel);
         }
         channelCombo.setSelectedItem(channel);
      }
      channelCombo.setToolTipText("The channel to deconvolve");
      channelCombo.addActionListener(e -> {
         final Object selected = channelCombo.getSelectedItem();
         settings_.putString(DeconvolutionPlugin.CHANNEL,
               selected == null || ALL_CHANNELS.equals(selected) ? "" : (String) selected);
      });
      panel.add(channelCombo, "span 2, growx");
      addCudaControls(panel);

      panel.add(new JSeparator(), "span 3, growx");
      panel.add(new JLabel("<html><b>Output</b></html>"), "span 3");
      addOutputControls(panel);

      // Processing of data that was acquired before: users choose between the
      // open data sets, which are named after their windows.
      panel.add(new JSeparator(), "span 3, growx");
      final JButton processButton = new JButton("Process");
      processButton.setToolTipText("Deconvolves the z-stacks of the selected open data set,"
            + " with the settings above");
      input_ = new JComboBox<>();
      refreshInputOptions();
      processButton.addActionListener(e -> {
         final String input = (String) input_.getSelectedItem();
         processButton.setEnabled(false);
         final Thread thread = new Thread(() -> {
            try {
               processData(input);
            } finally {
               SwingUtilities.invokeLater(() -> processButton.setEnabled(true));
            }
         }, "Deconvolution process data");
         thread.setDaemon(true);
         thread.start();
      });
      panel.add(processButton);
      panel.add(input_, "span 2, growx");

      final JButton helpButton = new JButton("Help");
      helpButton.setToolTipText("Opens " + HELP_URL + " in the web browser");
      helpButton.addActionListener(e ->
            new Thread(GUIUtils.makeURLRunnable(HELP_URL), "Deconvolution help").start());
      panel.add(helpButton, "span 3, align right");

      dialog_ = new JDialog(studio_.app().getMainWindow(), "Deconvolution Settings", false);
      dialog_.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
      dialog_.getContentPane().add(panel);
      dialog_.addWindowListener(new WindowAdapter() {
         @Override
         public void windowClosed(WindowEvent e) {
            unregisterForDisplayEvents();
         }
      });
      if (!registeredForDisplayEvents_) {
         studio_.displays().registerForEvents(this);
         registeredForDisplayEvents_ = true;
      }
      dialog_.pack();
      WindowPositioning.setUpLocationMemory(dialog_, this.getClass(), null);
      dialog_.setVisible(true);
   }

   // ------------------------------------------------------------------------------------
   // Channel table
   // ------------------------------------------------------------------------------------

   private void addChannelTable(JPanel panel) {
      tableModel_ = new DefaultTableModel(TABLE_COLUMNS, 0) {
         @Override
         public Class<?> getColumnClass(int column) {
            return column == 1 || column == 2 ? Double.class : String.class;
         }
      };
      for (ChannelSettings channel : ChannelSettings.parse(
            settings_.getString(DeconvolutionPlugin.CHANNEL_TABLE, ""))) {
         tableModel_.addRow(new Object[] {
               channel.name, channel.excitationNm, channel.emissionNm, channel.psfFile});
      }
      tableModel_.addTableModelListener(e -> storeChannelTable());
      table_ = new JTable(tableModel_);
      table_.setToolTipText("<html>Channels that are not listed use the wavelengths above."
            + "<br>A channel with a measured PSF file uses that instead of a theoretical"
            + " PSF.</html>");
      table_.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
      table_.getColumnModel().getColumn(3).setPreferredWidth(220);
      final JScrollPane scrollPane = new JScrollPane(table_);
      scrollPane.setPreferredSize(new Dimension(480, 96));
      panel.add(scrollPane, "span 3, growx");

      final JButton addButton = new JButton("Add Channels");
      addButton.setToolTipText("<html>Adds the channels of the current channel group and of"
            + " the active data set;<br>when there are none, an empty row to fill in."
            + "</html>");
      addButton.addActionListener(e -> addChannels());
      final JButton removeButton = new JButton("Remove");
      removeButton.setToolTipText("Removes the selected channel from the list");
      removeButton.addActionListener(e -> {
         final int row = table_.getSelectedRow();
         if (row >= 0) {
            stopTableEditing();
            tableModel_.removeRow(row);
         }
      });
      final JButton fileButton = new JButton("PSF File...");
      fileButton.setToolTipText("<html>Chooses a TIFF z-stack with the measured point spread"
            + " function of the<br>selected channel: the image of a single bead, without"
            + " much else.</html>");
      fileButton.addActionListener(e -> {
         final int row = selectedRowOrWarn();
         if (row >= 0) {
            final File file = FileDialogs.openFile(dialog_,
                  "Measured point spread function (TIFF z-stack)", PSF_FILE);
            if (file != null) {
               tableModel_.setValueAt(file.getAbsolutePath(), row, 3);
            }
         }
      });
      final JButton clearButton = new JButton("Clear PSF");
      clearButton.setToolTipText("Goes back to a theoretical point spread function for the"
            + " selected channel");
      clearButton.addActionListener(e -> {
         final int row = table_.getSelectedRow();
         if (row >= 0) {
            stopTableEditing();
            tableModel_.setValueAt("", row, 3);
         }
      });
      final JButton beadsButton = new JButton("PSF From Beads...");
      beadsButton.setToolTipText("Distills a point spread function from an open z-stack of"
            + " beads");
      beadsButton.addActionListener(e -> new BeadPsfDialog(studio_, dialog_, settings_,
            this::setPsfFile).setVisible(true));
      final JButton showButton = new JButton("Show PSF");
      showButton.setToolTipText("<html>Shows the point spread function that would be used"
            + " for the selected channel<br>(or for unlisted channels when none is"
            + " selected), on the pixel size and z step of<br>the data set chosen next to"
            + " the Process button.</html>");
      showButton.addActionListener(e -> showPsf(showButton));
      final JPanel buttons = new JPanel(new MigLayout("insets 0"));
      buttons.add(addButton);
      buttons.add(removeButton);
      buttons.add(fileButton);
      buttons.add(clearButton);
      buttons.add(beadsButton);
      buttons.add(showButton);
      panel.add(buttons, "span 3");
   }

   private void stopTableEditing() {
      if (table_.isEditing()) {
         table_.getCellEditor().stopCellEditing();
      }
   }

   private int selectedRowOrWarn() {
      stopTableEditing();
      final int row = table_.getSelectedRow();
      if (row < 0) {
         studio_.logs().showMessage("Please select a channel in the list first"
               + " (use Add Channels when the list is empty).", dialog_);
      }
      return row;
   }

   private List<ChannelSettings> channelsInTable() {
      final List<ChannelSettings> channels = new ArrayList<>();
      for (int row = 0; row < tableModel_.getRowCount(); row++) {
         final Object name = tableModel_.getValueAt(row, 0);
         final Object excitation = tableModel_.getValueAt(row, 1);
         final Object emission = tableModel_.getValueAt(row, 2);
         final Object file = tableModel_.getValueAt(row, 3);
         if (name == null || name.toString().trim().isEmpty()) {
            continue;
         }
         channels.add(new ChannelSettings(name.toString().trim(),
               excitation instanceof Double ? (Double) excitation
                     : settings_.getDouble(DeconvolutionPlugin.EXCITATION_NM,
                           DeconvolutionPlugin.DEFAULT_EXCITATION_NM),
               emission instanceof Double ? (Double) emission
                     : settings_.getDouble(DeconvolutionPlugin.EMISSION_NM,
                           DeconvolutionPlugin.DEFAULT_EMISSION_NM),
               file == null ? "" : file.toString()));
      }
      return channels;
   }

   private void storeChannelTable() {
      settings_.putString(DeconvolutionPlugin.CHANNEL_TABLE,
            ChannelSettings.format(channelsInTable()));
   }

   private void addChannels() {
      stopTableEditing();
      final Set<String> names = new LinkedHashSet<>();
      try {
         final String group = studio_.core().getChannelGroup();
         if (group != null && !group.isEmpty()) {
            for (String config : studio_.core().getAvailableConfigs(group).toArray()) {
               names.add(config);
            }
         }
      } catch (Exception e) {
         studio_.logs().logError(e, "Deconvolution: can not list the channels");
      }
      final DataViewer active = studio_.displays().getActiveDataViewer();
      if (active != null) {
         final List<String> activeNames =
               active.getDataProvider().getSummaryMetadata().getChannelNameList();
         if (activeNames != null) {
            names.addAll(activeNames);
         }
      }
      final double excitation = settings_.getDouble(DeconvolutionPlugin.EXCITATION_NM,
            DeconvolutionPlugin.DEFAULT_EXCITATION_NM);
      final double emission = settings_.getDouble(DeconvolutionPlugin.EMISSION_NM,
            DeconvolutionPlugin.DEFAULT_EMISSION_NM);
      final List<ChannelSettings> present = channelsInTable();
      boolean added = false;
      for (String name : names) {
         if (!name.isEmpty() && ChannelSettings.find(present, name) == null) {
            tableModel_.addRow(new Object[] {name, excitation, emission, ""});
            added = true;
         }
      }
      if (!added) {
         tableModel_.addRow(new Object[] {"Channel", excitation, emission, ""});
      }
   }

   /**
    * Enters the file of a measured PSF for a channel, adding the channel to the list when
    * it is not there.
    */
   private void setPsfFile(String channelName, File file) {
      if (tableModel_ == null) {
         return;
      }
      stopTableEditing();
      for (int row = 0; row < tableModel_.getRowCount(); row++) {
         if (channelName.equals(tableModel_.getValueAt(row, 0))) {
            tableModel_.setValueAt(file.getAbsolutePath(), row, 3);
            return;
         }
      }
      final double excitation = settings_.getDouble(DeconvolutionPlugin.EXCITATION_NM,
            DeconvolutionPlugin.DEFAULT_EXCITATION_NM);
      final double emission = settings_.getDouble(DeconvolutionPlugin.EMISSION_NM,
            DeconvolutionPlugin.DEFAULT_EMISSION_NM);
      tableModel_.addRow(new Object[] {
            channelName.isEmpty() ? "Channel" : channelName, excitation, emission,
            file.getAbsolutePath()});
   }

   /**
    * Shows the PSF of the selected channel, on the sampling of the data set that is
    * selected for processing.
    */
   private void showPsf(final JButton button) {
      stopTableEditing();
      final int row = table_.getSelectedRow();
      final String channelName = row >= 0 && tableModel_.getValueAt(row, 0) != null
            ? tableModel_.getValueAt(row, 0).toString().trim() : "";
      final DataProvider source = findInput((String) input_.getSelectedItem());
      if (source == null) {
         studio_.logs().showMessage("Please open the data set to deconvolve first: the point"
               + " spread function is shown\non its pixel size and z step.", dialog_);
         return;
      }
      final PropertyMap settings = settings_.toPropertyMap();
      button.setEnabled(false);
      final Thread thread = new Thread(() -> {
         try {
            final Image image = source.getAnyImage();
            final Double pixelSize = image == null ? null : image.getMetadata().getPixelSizeUm();
            final Double zStep = source.getSummaryMetadata().getZStepUm();
            final int nz = source.getNextIndex(Coords.Z);
            if (image == null || pixelSize == null || !(pixelSize > 0.0) || zStep == null
                  || zStep == 0.0 || nz < 2) {
               studio_.logs().showMessage("The selected data set has no z-stacks, or does"
                     + " not record its pixel size and z step.", dialog_);
               return;
            }
            final double zStepUm = Math.abs(zStep);
            final RichardsonLucy.Geometry g = DeconvolutionFactory.geometry(settings, nz,
                  image.getHeight(), image.getWidth(), pixelSize, zStepUm);
            final PsfModel model = new DeconvolutionFactory(settings, studio_)
                  .getPsf(channelName, g, pixelSize, zStepUm);
            final int halfPlanes = Math.min(SHOW_HALF_PLANES, (g.paddedNz - 1) / 2);
            final int halfPixels = Math.min(SHOW_HALF_PIXELS,
                  (Math.min(g.paddedNy, g.paddedNx) - 1) / 2);
            showPsf(studio_, Psf.render(model, 2 * halfPlanes + 1, 2 * halfPixels + 1,
                  2 * halfPixels + 1, pixelSize, zStepUm),
                  "PSF" + (channelName.isEmpty() ? "" : " " + channelName));
            studio_.logs().logMessage("Deconvolution: showing " + model.description());
         } catch (IOException | IllegalArgumentException e) {
            studio_.logs().showError(e, "Deconvolution: " + e.getMessage(), dialog_);
         } finally {
            SwingUtilities.invokeLater(() -> button.setEnabled(true));
         }
      }, "Deconvolution show PSF");
      thread.setDaemon(true);
      thread.start();
   }

   /**
    * Opens an image window with a point spread function.
    */
   static void showPsf(Studio studio, Psf psf, String name) throws IOException {
      final Datastore store = studio.data().createRAMDatastore();
      store.setName(name);
      store.setSummaryMetadata(studio.data().summaryMetadataBuilder()
            .intendedDimensions(studio.data().coordsBuilder().z(psf.nz).build())
            .zStepUm(psf.zStepUm > 0.0 ? psf.zStepUm : null)
            .prefix(name)
            .build());
      for (int z = 0; z < psf.nz; z++) {
         store.putImage(DeconvolutionProcessor.floatImage(psf.planes[z].clone(), psf.nx,
               psf.ny, studio.data().coordsBuilder().z(z).build(),
               studio.data().metadataBuilder()
                     .pixelSizeUm(psf.pixelSizeUm > 0.0 ? psf.pixelSizeUm : null).build()));
      }
      store.freeze();
      SwingUtilities.invokeLater(() -> studio.displays().createDisplay(store));
   }

   // ------------------------------------------------------------------------------------
   // GPU and output
   // ------------------------------------------------------------------------------------

   private void addCudaControls(JPanel panel) {
      // CUDA is only offered when an NVIDIA GPU, driver and our kernels are present
      final boolean cudaAvailable = CudaRichardsonLucy.isAvailable();
      final JCheckBox cudaBox = new JCheckBox("Use GPU (CUDA):");
      final JComboBox<String> cudaCombo = new JComboBox<>();
      for (String device : CudaRichardsonLucy.deviceNames()) {
         cudaCombo.addItem(device);
      }
      if (cudaAvailable) {
         cudaBox.setSelected(settings_.getBoolean(DeconvolutionPlugin.USE_CUDA, false));
         cudaBox.setToolTipText("<html>Deconvolves on the NVIDIA GPU, which is many times"
               + " faster. When the GPU has<br>too little memory for a stack, the CPU is"
               + " used.</html>");
         final String savedDevice = settings_.getString(DeconvolutionPlugin.CUDA_DEVICE, "");
         if (CudaRichardsonLucy.deviceNames().contains(savedDevice)) {
            cudaCombo.setSelectedItem(savedDevice);
         }
         if (cudaCombo.getSelectedItem() != null) {
            settings_.putString(DeconvolutionPlugin.CUDA_DEVICE,
                  (String) cudaCombo.getSelectedItem());
         }
         cudaCombo.setEnabled(cudaBox.isSelected());
         cudaBox.addActionListener(e -> {
            settings_.putBoolean(DeconvolutionPlugin.USE_CUDA, cudaBox.isSelected());
            cudaCombo.setEnabled(cudaBox.isSelected());
            showCufftHintOnce();
         });
         // later, so that the dialog exists
         SwingUtilities.invokeLater(this::showCufftHintOnce);
         cudaCombo.addActionListener(e -> settings_.putString(
               DeconvolutionPlugin.CUDA_DEVICE, (String) cudaCombo.getSelectedItem()));
      } else {
         studio_.logs().logMessage("Deconvolution: CUDA not available: "
               + CudaRichardsonLucy.unavailableReason());
         cudaBox.setEnabled(false);
         cudaCombo.setEnabled(false);
         cudaBox.setToolTipText(CudaRichardsonLucy.unavailableReason());
         cudaCombo.setToolTipText(CudaRichardsonLucy.unavailableReason());
      }
      panel.add(cudaBox);
      panel.add(cudaCombo, "span 2, growx");
   }

   private void addOutputControls(JPanel panel) {
      final JComboBox<String> outputCombo = new JComboBox<>();
      outputCombo.addItem(DeconvolutionPlugin.OPTION_RAM);
      outputCombo.addItem(DeconvolutionPlugin.OPTION_MULTI_TIFF);
      outputCombo.setSelectedItem(settings_.getString(DeconvolutionPlugin.OUTPUT_OPTION,
            DeconvolutionPlugin.OPTION_RAM));
      final JTextField pathField = new JTextField(
            settings_.getString(DeconvolutionPlugin.OUTPUT_PATH, ""), 20);
      final JButton browseButton = new JButton("...");
      final JCheckBox showBox = new JCheckBox("Show deconvolved images",
            settings_.getBoolean(DeconvolutionPlugin.SHOW, true));
      final Runnable enableOutputControls = () -> {
         final boolean toDisk = DeconvolutionPlugin.OPTION_MULTI_TIFF.equals(
               outputCombo.getSelectedItem());
         pathField.setEnabled(toDisk);
         browseButton.setEnabled(toDisk);
         showBox.setEnabled(toDisk);
      };
      outputCombo.addActionListener(e -> {
         settings_.putString(DeconvolutionPlugin.OUTPUT_OPTION,
               (String) outputCombo.getSelectedItem());
         enableOutputControls.run();
      });
      pathField.getDocument().addDocumentListener(new DocumentListener() {
         private void update() {
            settings_.putString(DeconvolutionPlugin.OUTPUT_PATH, pathField.getText());
         }

         @Override
         public void insertUpdate(DocumentEvent e) {
            update();
         }

         @Override
         public void removeUpdate(DocumentEvent e) {
            update();
         }

         @Override
         public void changedUpdate(DocumentEvent e) {
            update();
         }
      });
      browseButton.addActionListener(e -> {
         File result = FileDialogs.openDir(dialog_,
               "Directory to save deconvolved images to", FileDialogs.MM_DATA_SET);
         if (result != null) {
            pathField.setText(result.getAbsolutePath());
         }
      });
      showBox.addActionListener(e -> settings_.putBoolean(DeconvolutionPlugin.SHOW,
            showBox.isSelected()));
      panel.add(new JLabel("Save:"));
      panel.add(outputCombo, "span 2, growx");
      panel.add(new JLabel("Directory:"));
      panel.add(pathField, "growx");
      panel.add(browseButton);
      panel.add(showBox, "span 3");
      enableOutputControls.run();
   }

   // ------------------------------------------------------------------------------------
   // Processing of open data
   // ------------------------------------------------------------------------------------

   private void unregisterForDisplayEvents() {
      if (registeredForDisplayEvents_) {
         registeredForDisplayEvents_ = false;
         studio_.displays().unregisterForEvents(this);
      }
   }

   @Subscribe
   public void onDisplayAboutToShow(DataViewerAddedEvent event) {
      SwingUtilities.invokeLater(this::refreshInputOptions);
   }

   @Subscribe
   public void onDisplayDestroyed(DataViewerWillCloseEvent event) {
      SwingUtilities.invokeLater(this::refreshInputOptions);
   }

   /**
    * Rebuilds the options in the drop-down menu of data sets to process.
    */
   private void refreshInputOptions() {
      if (input_ == null) {
         return;
      }
      final String currentSelection = (String) input_.getSelectedItem();
      input_.removeAllItems();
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
      if (currentSelection != null) {
         input_.setSelectedItem(currentSelection);
      }
   }

   /** The open data set with a window of the given name, or null. */
   private DataProvider findInput(String input) {
      if (input != null) {
         for (DisplayWindow display : studio_.displays().getAllImageWindows()) {
            if (display.getName().contentEquals(input)) {
               return display.getDataProvider();
            }
         }
      }
      return null;
   }

   /**
    * Deconvolves the z-stacks of an open data set, with the current settings.  The output
    * goes where the settings say, as during acquisition.  Runs on its own thread; shows
    * progress and can be canceled.
    *
    * @param input name of the window of the data set
    */
   private void processData(String input) {
      final DataProvider source = findInput(input);
      if (source == null) {
         studio_.logs().showError(input == null
               ? "Please open a data set with z-stacks first."
               : "The data source named " + input + " is no longer available.", dialog_);
         return;
      }
      final SummaryMetadata summary = source.getSummaryMetadata();
      // Stack after stack, so that only one stack is underway at a time.
      final List<Coords> coords = new ArrayList<>();
      for (Coords c : source.getUnorderedImageCoords()) {
         coords.add(c);
      }
      coords.sort((Coords o1, Coords o2) -> {
         for (String axis : STACK_ORDER) {
            if (o1.getIndex(axis) != o2.getIndex(axis)) {
               return o1.getIndex(axis) < o2.getIndex(axis) ? -1 : 1;
            }
         }
         return 0;
      });

      final ProgressMonitor monitor = new ProgressMonitor(dialog_,
            "Deconvolving...                                                    \t", "", 0,
            Math.max(1, coords.size()));
      monitor.setMillisToDecideToPopup(0);
      monitor.setMillisToPopup(0);
      // The processor is used on its own, rather than in a pipeline, so that
      // the images it passes through are not stored a second time.
      final DeconvolutionProcessor processor = (DeconvolutionProcessor)
            new DeconvolutionFactory(settings_.toPropertyMap(), studio_).createProcessor();
      processor.setStatusListener(text ->
            SwingUtilities.invokeLater(() -> monitor.setNote(text)));
      // Deconvolution goes on after the last image was handed over: keep watching the
      // Cancel button.
      final Timer cancelWatch = new Timer(250, e -> {
         if (monitor.isCanceled()) {
            processor.abort();
         }
      });
      cancelWatch.start();
      final ProcessorContext context = new ProcessorContext() {
         @Override
         public void outputImage(Image image) {
         }

         @Override
         public SummaryMetadata getSummaryMetadata() {
            return summary;
         }
      };
      try {
         processor.processSummaryMetadata(summary);
         int i = 0;
         for (Coords c : coords) {
            if (monitor.isCanceled()) {
               processor.abort();
               break;
            }
            final Image image = source.getImage(c);
            if (image != null) {
               processor.processImage(image, context);
            }
            i++;
            // the last step is kept for the deconvolution of the last stack
            final int progress = Math.min(i, coords.size() - 1);
            SwingUtilities.invokeLater(() -> monitor.setProgress(progress));
         }
      } catch (IOException e) {
         studio_.logs().showError(e, "Deconvolution: error reading data", dialog_);
      } finally {
         // waits for the deconvolution of the last stack(s)
         processor.cleanup(context);
         cancelWatch.stop();
         SwingUtilities.invokeLater(monitor::close);
      }
   }

   /**
    * Explains how to install cuFFT, the first time the GPU is selected on a computer
    * without it.
    */
   private void showCufftHintOnce() {
      if (!settings_.getBoolean(DeconvolutionPlugin.USE_CUDA, false)
            || settings_.getBoolean(DeconvolutionPlugin.CUFFT_HINT_SHOWN, false)
            || dialog_ == null || !CudaRichardsonLucy.isAvailable()
            || CudaFftLibrary.isAvailable()) {
         return;
      }
      settings_.putBoolean(DeconvolutionPlugin.CUFFT_HINT_SHOWN, true);
      studio_.logs().logMessage("Deconvolution: " + CudaFftLibrary.unavailableReason());
      final JTextArea text = new JTextArea(CUFFT_HINT);
      text.setEditable(false);
      text.setOpaque(false);
      text.setFont(new JLabel().getFont());
      JOptionPane.showMessageDialog(dialog_, text, "Deconvolution: faster on the GPU",
            JOptionPane.INFORMATION_MESSAGE);
   }

   @Override
   public PropertyMap getSettings() {
      return settings_.toPropertyMap();
   }

   @Override
   public void cleanup() {
      unregisterForDisplayEvents();
      if (dialog_ != null) {
         dialog_.dispose();
         dialog_ = null;
      }
   }
}
