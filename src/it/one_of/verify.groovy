def run = { File dir, String... command ->
  println "[INFO] ${dir.name}: ${command.join(' ')}"
  def proc = new ProcessBuilder(command).directory(dir).redirectErrorStream(true).start()
  proc.inputStream.eachLine { println it }
  assert proc.waitFor() == 0
}

['typed', 'dynamic', 'discriminator', 'any_of'].each { mode ->
  def dir = new File(basedir as File, mode)
  // the generated code should not give people anything to complain about
  new File(dir, 'analysis_options.yaml').text = 'include: package:flutter_lints/flutter.yaml\n'
  new File(dir, 'test').mkdirs()
  new File(dir, 'test/api_test.dart').text = new File(basedir as File, "test/${mode}_test.dart").text

  run(dir, 'dart', 'pub', 'get')
  run(dir, 'dart', 'analyze', '--fatal-infos', '.')
  run(dir, 'dart', 'test')
}

// anything else is treated as a failure
true
