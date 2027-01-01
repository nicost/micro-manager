package org.micromanager.deconvolution;

import java.util.ArrayList;
import java.util.List;

/**
 * What the plugin needs to know about one channel: its wavelengths for a theoretical
 * point spread function, or the file with a measured one.
 */
final class ChannelSettings {
   final String name;
   final double excitationNm;
   final double emissionNm;
   /** Path of a TIFF file with a measured PSF; empty to use a theoretical PSF. */
   final String psfFile;

   ChannelSettings(String name, double excitationNm, double emissionNm, String psfFile) {
      this.name = name == null ? "" : name;
      this.excitationNm = excitationNm;
      this.emissionNm = emissionNm;
      this.psfFile = psfFile == null ? "" : psfFile.trim();
   }

   /**
    * Reads the channels from the text in which they are stored: a line per channel, with
    * tabs between name, excitation wavelength, emission wavelength and PSF file.  Lines
    * that can not be read are skipped.
    */
   static List<ChannelSettings> parse(String text) {
      final List<ChannelSettings> result = new ArrayList<>();
      if (text == null) {
         return result;
      }
      for (String line : text.split("\n")) {
         final String[] fields = line.split("\t", -1);
         if (fields.length < 3 || fields[0].isEmpty()) {
            continue;
         }
         try {
            result.add(new ChannelSettings(fields[0], Double.parseDouble(fields[1]),
                  Double.parseDouble(fields[2]), fields.length > 3 ? fields[3] : ""));
         } catch (NumberFormatException e) {
            // skip this line
         }
      }
      return result;
   }

   /**
    * The opposite of {@link #parse}.
    */
   static String format(List<ChannelSettings> channels) {
      final StringBuilder builder = new StringBuilder();
      for (ChannelSettings channel : channels) {
         builder.append(clean(channel.name)).append('\t').append(channel.excitationNm)
               .append('\t').append(channel.emissionNm).append('\t')
               .append(clean(channel.psfFile)).append('\n');
      }
      return builder.toString();
   }

   private static String clean(String text) {
      return text.replace('\t', ' ').replace('\n', ' ');
   }

   /**
    * The settings of the channel with the given name, or null when it is not listed.
    */
   static ChannelSettings find(List<ChannelSettings> channels, String name) {
      for (ChannelSettings channel : channels) {
         if (channel.name.equals(name)) {
            return channel;
         }
      }
      return null;
   }
}
